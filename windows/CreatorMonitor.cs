using System;
using System.Drawing;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

internal static class MonitorProtocol
{
    public static string PairingCode(byte[] certificate, byte[] challenge)
    {
        byte[] bytes = new byte[certificate.Length + challenge.Length];
        certificate.CopyTo(bytes, 0);
        challenge.CopyTo(bytes, certificate.Length);
        using (var sha = SHA256.Create())
        {
            string hex = BitConverter.ToString(sha.ComputeHash(bytes), 0, 6).Replace("-", "");
            return hex.Substring(0, 4) + "-" + hex.Substring(4, 4) + "-" + hex.Substring(8);
        }
    }

    public static byte[] ReadBlock(BinaryReader input, int limit)
    {
        int size = IPAddress.NetworkToHostOrder(input.ReadInt32());
        if (size < 0 || size > limit) throw new InvalidDataException();
        byte[] data = input.ReadBytes(size);
        if (data.Length != size) throw new EndOfStreamException();
        return data;
    }

    public static void Receive(TcpClient client, IPAddress ip, Action<string> showCode, Action<string, byte[]> showFrame)
    {
        if (!client.ConnectAsync(ip, 49531).Wait(7000)) throw new TimeoutException();
        client.NoDelay = true;
        client.ReceiveTimeout = 50000;
        client.SendTimeout = 5000;
        // The phone approves a fingerprint derived from the actual TLS certificate
        // and a new viewer challenge before sending any preview data.
        using (var tls = new SslStream(client.GetStream(), false,
            (sender, cert, chain, errors) => cert != null))
        {
            tls.AuthenticateAsClient("CreatorCamera", null, SslProtocols.Tls12, false);
            var challenge = new byte[16];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(challenge);
            var code = PairingCode(tls.RemoteCertificate.GetRawCertData(), challenge);
            showCode(code);
            tls.WriteByte(1);
            tls.Write(challenge, 0, challenge.Length);
            using (var reader = new BinaryReader(tls, Encoding.UTF8, true))
            {
                while (true)
                {
                    tls.WriteByte(2);
                    var info = Encoding.UTF8.GetString(ReadBlock(reader, 1024));
                    client.ReceiveTimeout = 5000;
                    var jpeg = ReadBlock(reader, 2 * 1024 * 1024);
                    showFrame(info, jpeg);
                }
            }
        }
    }
}

internal sealed class CreatorMonitor : Form
{
    private readonly TextBox address = new TextBox();
    private readonly Button hotspot = new Button();
    private readonly Button connect = new Button();
    private readonly PictureBox preview = new PictureBox();
    private readonly Label status = new Label();
    private readonly Label hint = new Label();
    private readonly CheckBox mirror = new CheckBox();
    private TcpClient active;
    private bool fullScreen;
    private readonly FlowLayoutPanel controls = new FlowLayoutPanel();
    private FormWindowState previousState;

    [STAThread]
    private static void Main()
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new CreatorMonitor());
    }

    private CreatorMonitor()
    {
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        Text = "Creator Camera  /  Wi-Fi monitor";
        Font = new Font("Segoe UI", 11);
        BackColor = Color.FromArgb(19, 22, 25);
        ForeColor = Color.WhiteSmoke;
        MinimumSize = new Size(860, 440);
        ClientSize = new Size(1080, 680);
        StartPosition = FormStartPosition.CenterScreen;
        AutoScaleDimensions = new SizeF(96f, 96f);
        AutoScaleMode = AutoScaleMode.Dpi;
        KeyPreview = true;
        controls.Dock = DockStyle.Top;
        controls.Height = 64;
        controls.Padding = new Padding(14, 12, 0, 0);
        controls.WrapContents = false;
        var title = new Label { Text = "Phone IP", AutoSize = true, Padding = new Padding(0, 6, 6, 0) };
        address.Width = 168;
        address.Margin = new Padding(2, 6, 12, 0);
        address.AccessibleName = "Phone IPv4 address";
        connect.Text = "Connect";
        connect.Size = new Size(126, 36);
        connect.FlatStyle = FlatStyle.Flat;
        connect.BackColor = Color.FromArgb(245, 199, 134);
        connect.ForeColor = BackColor;
        connect.Click += delegate { ToggleConnection(); };
        AcceptButton = connect;
        mirror.Text = "Mirror";
        mirror.AutoSize = true;
        mirror.Margin = new Padding(22, 8, 18, 0);
        var full = new Button { Text = "Full screen  F11", Width = 158, Height = 36, FlatStyle = FlatStyle.Flat };
        full.Click += delegate { ToggleFullScreen(); };
        hotspot.Text = "Phone hotspot";
        hotspot.Size = new Size(142, 36);
        hotspot.FlatStyle = FlatStyle.Flat;
        hotspot.Click += delegate { SuggestGateway(); };
        controls.Controls.AddRange(new Control[] { hotspot, title, address, connect, mirror, full });
        status.Dock = DockStyle.Bottom;
        status.Height = 52;
        status.TextAlign = ContentAlignment.MiddleCenter;
        status.ForeColor = Color.FromArgb(245, 199, 134);
        status.Text = "Disconnected";
        preview.Dock = DockStyle.Fill;
        preview.SizeMode = PictureBoxSizeMode.Zoom;
        preview.BackColor = Color.Black;
        hint.Dock = DockStyle.Fill;
        hint.TextAlign = ContentAlignment.MiddleCenter;
        hint.Text = "Join the phone’s hotspot on this PC and click Phone hotspot.\r\nTap PC monitor in Creator Camera and check the IP above, then click Connect.\r\nOn shared Wi-Fi, enter the phone’s displayed IP manually.";
        hint.Font = new Font("Segoe UI", 14);
        preview.Controls.Add(hint);
        Controls.Add(preview);
        Controls.Add(controls);
        Controls.Add(status);
        KeyDown += (sender, e) => {
            if (e.KeyCode == Keys.F11 || (fullScreen && e.KeyCode == Keys.Escape)) ToggleFullScreen();
        };
        FormClosed += delegate { Disconnect("Disconnected"); };
    }

    private void SuggestGateway()
    {
        address.Clear();
        try
        {
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (adapter.OperationalStatus != OperationalStatus.Up ||
                    adapter.NetworkInterfaceType != NetworkInterfaceType.Wireless80211) continue;
                foreach (var entry in adapter.GetIPProperties().GatewayAddresses)
                {
                    var ip = entry.Address;
                    if (ip.AddressFamily != AddressFamily.InterNetwork || ip.Equals(IPAddress.Any)) continue;
                    address.Text = ip.ToString();
                    hint.Text = "Wi-Fi gateway    " + ip + "\r\nTap PC monitor on your phone. Select this IP if prompted.\r\nIf it differs, type the IP displayed on the phone. Then click Connect.";
                    return;
                }
            }
        }
        catch (NetworkInformationException) { }
        hint.Text = "No Wi-Fi gateway found. Join the phone’s hotspot and try again,\r\nor type the address shown by PC monitor on your phone.";
    }

    private void ToggleFullScreen()
    {
        fullScreen = !fullScreen;
        controls.Visible = !fullScreen;
        if (fullScreen) previousState = WindowState;
        WindowState = FormWindowState.Normal;
        FormBorderStyle = fullScreen ? FormBorderStyle.None : FormBorderStyle.Sizable;
        WindowState = fullScreen ? FormWindowState.Maximized : previousState;
    }

    private void Disconnect(string message)
    {
        var client = active;
        active = null;
        if (client != null) client.Close();
        var old = preview.Image;
        preview.Image = null;
        if (old != null) old.Dispose();
        hint.Text = message;
        hint.Visible = true;
        status.Text = "Disconnected";
        status.ForeColor = Color.FromArgb(245, 199, 134);
        hotspot.Enabled = address.Enabled = true;
        connect.Text = "Connect";
    }

    private void ToggleConnection()
    {
        if (active != null) { Disconnect("Preview disconnected."); return; }
        IPAddress ip;
        if (!IPAddress.TryParse(address.Text.Trim(), out ip) || ip.AddressFamily != AddressFamily.InterNetwork)
        {
            hint.Text = "Enter the address shown on the phone, for example 192.168.1.25";
            return;
        }
        var client = new TcpClient();
        active = client;
        connect.Text = "Disconnect";
        hotspot.Enabled = address.Enabled = false;
        hint.Text = "Connecting to " + ip + "…";
        status.Text = "Connecting";
        new Thread(() => Receive(client, ip)) { IsBackground = true }.Start();
    }

    private void Receive(TcpClient client, IPAddress ip)
    {
        try
        {
            MonitorProtocol.Receive(client, ip,
                code => Invoke((Action)delegate {
                    if (active != client) return;
                    hint.Text = "Pairing code    " + code + "\r\nTap Allow on your phone only if the codes match.";
                    status.Text = "Waiting for phone approval";
                }),
                (info, jpeg) => Invoke((Action)delegate {
                    if (active != client) return;
                    var old = preview.Image;
                    Bitmap frame = null;
                    if (jpeg.Length > 0)
                    {
                        using (var bytes = new MemoryStream(jpeg))
                        using (var decoded = Image.FromStream(bytes, false, true))
                            frame = new Bitmap(decoded);
                        if (mirror.Checked) frame.RotateFlip(RotateFlipType.RotateNoneFlipX);
                    }
                    preview.Image = frame;
                    if (old != null) old.Dispose();
                    hint.Visible = frame == null;
                    if (frame == null) hint.Text = "Waiting for camera preview…";
                    status.Text = info;
                    status.ForeColor = info.StartsWith("REC ") ? Color.Salmon : Color.WhiteSmoke;
                }));
        }
        catch (Exception exception)
        {
            var cause = exception.GetBaseException();
            string reason;
            if (exception is AuthenticationException)
                reason = "TLS pairing failed. Check device clocks and update both apps.";
            else if (cause is TimeoutException || cause is SocketException)
                reason = "Phone unreachable or timed out. Check the hotspot and IP. Tap PC monitor on the phone.";
            else if (cause is EndOfStreamException)
                reason = "Phone closed the stream. Check pairing approval and keep the camera open.";
            else
                reason = "Preview interrupted. Reopen PC monitor and reconnect.";
            try
            {
                BeginInvoke((Action)delegate {
                    if (active == client)
                        Disconnect(reason + "\r\n" + ip + ":49531   ·   " + cause.Message);
                });
            }
            catch (InvalidOperationException) { }
        }
        finally { client.Close(); }
    }
}
