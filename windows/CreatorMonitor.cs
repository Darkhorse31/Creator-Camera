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

    public static void Receive(TcpClient client, IPAddress ip, Action<string> showCode, Action<string, byte[]> showFrame, Action secure = null)
    {
        if (!client.ConnectAsync(ip, 49531).Wait(7000)) throw new TimeoutException();
        client.NoDelay = true;
        if (secure != null) secure();
        client.ReceiveTimeout = 15000;
        client.SendTimeout = 5000;
        // The phone approves a fingerprint derived from the actual TLS certificate
        // and a new viewer challenge before sending any preview data.
        using (var tls = new SslStream(client.GetStream(), false,
            (sender, cert, chain, errors) => cert != null))
        {
            tls.AuthenticateAsClient("CreatorCamera", null, SslProtocols.Tls12, false);
            client.ReceiveTimeout = 55000;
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
    private readonly Panel controls = new Panel();
    private readonly Panel top = new Panel();
    private readonly Panel setup = new Panel();
    private readonly Label heading = new Label();
    private readonly Label phase = new Label();
    private readonly Label detail = new Label();
    private readonly Button wifi = new Button();
    private readonly Button copy = new Button();
    private readonly Color amber = Color.FromArgb(255,191,41);
    private readonly Color dark = Color.FromArgb(15,18,23);
    private readonly Color button = Color.FromArgb(40,46,56);
    private readonly Color secondary = Color.FromArgb(174,185,201);
    private FormWindowState previousState;
    private string diagnostic;

    private void Place(Control parent, Control item, string text, int x, int y, int w, int h, float size, bool bold)
    {
        item.Text = text;
        item.Font = new Font("Segoe UI", size, bold ? FontStyle.Bold : FontStyle.Regular);
        item.SetBounds(x,y,w,h);
        var label = item as Label;
        if (label != null) { label.TextAlign = ContentAlignment.MiddleLeft; label.ForeColor = secondary; }
        var action = item as Button;
        if (action != null) {
            action.FlatStyle = FlatStyle.Flat;
            action.FlatAppearance.BorderSize = 0;
            action.BackColor = button;
            action.Cursor = Cursors.Hand;
        }
        parent.Controls.Add(item);
    }

    private void Screen(string state, string title, string body)
    {
        phase.ForeColor = amber;
        phase.Text = state;
        heading.Text = title;
        hint.Text = body;
        setup.Visible = true;
        status.ForeColor = secondary;
        status.Text = "Camera preview   /   Waiting for video";
    }

    private void Mode(bool phone)
    {
        wifi.BackColor = phone ? button : amber;
        hotspot.BackColor = phone ? amber : button;
        wifi.ForeColor = phone ? Color.White : dark;
        hotspot.ForeColor = phone ? dark : Color.White;
        copy.Visible = false;
        address.Clear();
        Screen("SETUP", "Connect your camera", phone
            ? "Join your phone’s hotspot on this PC. Tap PC monitor on the phone and check that the addresses match."
            : "Connect both devices to the same Wi-Fi. Tap PC monitor in Creator Camera and enter the phone IP on the left.");
        connect.Text = "Connect";
        if (phone) SuggestGateway();
        address.Focus();
    }

    [STAThread]
    private static void Main()
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new CreatorMonitor());
    }

    private Bitmap StudioIcon()
    {
        using (var stream = typeof(CreatorMonitor).Assembly.GetManifestResourceStream("Studio.png"))
        {
            if (stream == null) return Icon.ToBitmap();
            using (var artwork = Image.FromStream(stream)) return new Bitmap(artwork, 96, 96);
        }
    }

    private CreatorMonitor()
    {
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        SuspendLayout();
        Text = "Creator Camera   /   Studio Monitor   0.4.2";
        AutoScaleDimensions = new SizeF(96f,96f);
        AutoScaleMode = AutoScaleMode.Dpi;
        BackColor = dark;
        ForeColor = Color.WhiteSmoke;
        MinimumSize = new Size(840,530);
        ClientSize = new Size(1100,675);
        StartPosition = FormStartPosition.CenterScreen;
        KeyPreview = true;
        controls.BackColor = Color.FromArgb(24,28,35);
        controls.Dock = DockStyle.Left;
        controls.Width = 286;
        controls.AutoScroll = true;
        var logo = new PictureBox { Image = StudioIcon(), SizeMode = PictureBoxSizeMode.Zoom };
        Place(controls,logo,"",22,25,36,36,10,false);
        var brand = new Label();
        Place(controls,brand,"Creator Camera",67,21,209,42,16,true);
        brand.ForeColor = Color.White;
        Place(controls,new Label(),"CONNECTION",23,100,230,24,9,true);
        Place(controls,wifi,"Shared Wi-Fi",24,134,115,40,10,true);
        Place(controls,hotspot,"Hotspot",143,134,119,40,10,true);
        wifi.Click += delegate { Mode(false); };
        hotspot.Click += delegate { Mode(true); };
        Place(controls,new Label(),"Phone IP address",23,199,230,26,10,true);
        var field = new Panel { BackColor = dark };
        Place(controls,field,"",24,232,238,43,10,false);
        address.BorderStyle = BorderStyle.None;
        address.BackColor = dark;
        address.ForeColor = Color.White;
        address.AccessibleName = "Phone IP address";
        Place(field,address,"",12,10,214,27,13,false);
        Place(controls,connect,"Connect",24,290,238,44,11,true);
        connect.BackColor = amber;
        connect.ForeColor = dark;
        connect.Click += delegate { ToggleConnection(); };
        AcceptButton = connect;
        Place(controls,new Label(),"PREVIEW",23,374,220,22,9,true);
        Place(controls,mirror,"  Mirror on this PC",25,408,235,32,10,false);
        Place(controls,copy,"Copy connection details",24,457,238,36,10,false);
        copy.Click += delegate {
            try { Clipboard.SetText(diagnostic); copy.Text = "Copied"; }
            catch (System.Runtime.InteropServices.ExternalException) { copy.Text = "Clipboard busy · retry"; }
        };
        top.Dock = DockStyle.Top;
        top.Height = 68;
        top.Width = ClientSize.Width-controls.Width;
        Place(top,phase,"SETUP",24,13,285,42,10,true);
        phase.ForeColor = amber;
        var full = new Button();
        Place(top,full,"Full screen   F11",top.Width-177,15,153,38,10,false);
        full.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        full.Click += delegate { ToggleFullScreen(); };
        status.Dock = DockStyle.Bottom;
        status.Height = 52;
        status.Font = new Font("Segoe UI",10);
        status.TextAlign = ContentAlignment.MiddleCenter;
        status.ForeColor = secondary;
        preview.Dock = DockStyle.Fill;
        preview.SizeMode = PictureBoxSizeMode.Zoom;
        preview.BackColor = Color.Black;
        setup.Dock = DockStyle.Fill;
        setup.BackColor = Color.FromArgb(11,14,19);
        var card = new Panel { Size = new Size(470,250) };
        var mark = new Panel();
        mark.Paint += (sender,e) => {
            var g = e.Graphics;
            g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            g.ScaleTransform(mark.Width / 84f,mark.Height / 56f);
            using (var pen = new Pen(secondary, 2)) {
                for (int i=0; i<4; i++) {
                    int x = (i%2 == 0) ? 3 : 81, y = i < 2 ? 3 : 53;
                    g.DrawLine(pen,x,y,x+(x==3 ? 14 : -14),y);
                    g.DrawLine(pen,x,y,x,y+(y==3 ? 12 : -12));
                }
            }
            using (var brush = new SolidBrush(amber)) {
                g.FillRectangle(brush,21,16,31,24);
                g.FillPolygon(brush, new Point[]{new Point(56,23),new Point(65,17),new Point(65,39),new Point(56,33)});
            }
        };
        Place(card,mark,"",193,4,84,56,10,false);
        Place(card,heading,"",0,71,470,49,19,true);
        heading.ForeColor = Color.White;
        heading.TextAlign = ContentAlignment.MiddleCenter;
        Place(card,hint,"",14,121,442,82,11,false);
        hint.TextAlign = ContentAlignment.TopCenter;
        Place(card,detail,"LOCAL PREVIEW     /     TLS 1.2",0,211,470,26,9,true);
        detail.TextAlign = ContentAlignment.MiddleCenter;
        detail.ForeColor = Color.FromArgb(127,143,164);
        setup.Controls.Add(card);
        setup.Resize += delegate { card.Location = new Point((setup.Width-card.Width)/2,(setup.Height-card.Height)/2); };
        preview.Controls.Add(setup);
        Controls.Add(preview);
        Controls.Add(top);
        Controls.Add(status);
        Controls.Add(controls);
        ResumeLayout(true);
        Mode(false);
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
        controls.Visible = top.Visible = !fullScreen;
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
        if (fullScreen) ToggleFullScreen();
        Screen("OFFLINE", "Camera disconnected", message);
        status.ForeColor = Color.FromArgb(245, 199, 134);
        wifi.Enabled = hotspot.Enabled = address.Enabled = true;
        connect.Text = "Connect";
    }

    private void ToggleConnection()
    {
        if (active != null) { Disconnect("Preview disconnected."); return; }
        copy.Visible = false;
        IPAddress ip;
        if (address.Text.Trim().Split(new[] { '.' }).Length != 4 || !IPAddress.TryParse(address.Text.Trim(), out ip) || ip.AddressFamily != AddressFamily.InterNetwork)
        {
            Screen("SETUP", "Check the phone IP", "Enter the four-part address shown on the phone, for example 192.168.1.25.");
            return;
        }
        var client = new TcpClient();
        active = client;
        connect.Text = "Disconnect";
        wifi.Enabled = hotspot.Enabled = address.Enabled = false;
        Screen("01    NETWORK", "Reaching your phone",ip.ToString());
        status.Text = "Connecting";
        new Thread(() => Receive(client, ip)) { IsBackground = true }.Start();
    }

    private void Receive(TcpClient client, IPAddress ip)
    {
        int stage = 0;
        try
        {
            MonitorProtocol.Receive(client, ip,
                code => Invoke((Action)delegate {
                    if (active != client) return;
                    stage = 2;
                    Screen("03    APPROVAL",code,"Check this code on your phone. Tap Allow only if both codes match.");
                    status.Text = "Waiting for approval   /   45 seconds";
                }),
                (info, jpeg) => Invoke((Action)delegate {
                    if (active != client) return;
                    stage = 3;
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
                    setup.Visible = frame == null;
                    if (frame == null) Screen("CONNECTED","Waiting for camera","Keep Creator Camera in the foreground.");
                    else {
                        phase.Text = info.StartsWith("REC ") ? "RECORDING" : "LIVE PREVIEW";
                        phase.ForeColor = info.StartsWith("REC ") ? Color.Salmon : Color.FromArgb(90,218,174);
                    }
                    status.Text = info;
                    status.ForeColor = info.StartsWith("REC ") ? Color.Salmon : Color.WhiteSmoke;
                }), () => Invoke((Action)delegate {
                    if (active != client) return;
                    stage = 1;
                    Screen("02    SECURITY", "Securing preview", "Phone reached. Starting encrypted pairing…");
                }));
        }
        catch (Exception exception)
        {
            var cause = exception.GetBaseException();
            var titles = new[] { "Phone unreachable", "Secure pairing failed", "Approval ended", "Preview paused" };
            var help = new[] {
                "Check that PC monitor is on and the IP matches. Guest Wi-Fi may block local devices.",
                "The phone answered but TLS did not finish. Update both apps to 0.4.2 or later. Restart PC monitor and try again.",
                "Reconnect and approve the matching code on the phone within 45 seconds.",
                "Check the network and keep Creator Camera open, then reconnect."
            };
            try
            {
                BeginInvoke((Action)delegate {
                    if (active != client) return;
                    Disconnect(help[stage]);
                    Screen("CONNECTION   /   E0" + (stage+1), titles[stage], help[stage]);
                    phase.ForeColor = Color.Salmon;
                    diagnostic = "Monitor 0.4.2 | " + titles[stage] + " | " + ip + ":49531 | " + cause.GetType().Name + " | " + cause.Message;
                    copy.Text = "Copy connection details";
                    copy.Visible = true;
                    status.Text = ip + "   /   " + cause.GetType().Name;
                    connect.Text = "Retry";
                });
            }
            catch (InvalidOperationException) { }
        }
        finally { client.Close(); }
    }
}
