using System;
using System.Drawing;
using System.Drawing.Text;
using System.Runtime.InteropServices;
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

internal sealed class MonitorRequest
{
    public readonly byte Action;
    public readonly ushort X;
    public readonly ushort Y;
    public readonly string Destination;

    public MonitorRequest(byte action, ushort x = 32768, ushort y = 32768, string destination = null)
    {
        Action = action;
        X = x;
        Y = y;
        Destination = destination;
    }
}

internal static class MonitorProtocol
{
    internal static string MarkerPath(string take)
    {
        return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "CreatorCamera", "FirstCut", take + ".markers");
    }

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

    public static void Receive(TcpClient client, IPAddress ip, Action<string> showCode, Action<string, byte[]> showFrame, Action secure = null,
        Func<MonitorRequest> pending = null, Func<bool> showPreview = null,
        Action<string> feedback = null, Action<string> saved = null,
        Action<string, string[]> showClips = null, Action<System.Diagnostics.Stopwatch> onStatus = null)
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
                bool remote = false;
                while (true)
                {
                    MonitorRequest command = remote && pending != null ? pending() : null;
                    if (command != null)
                    {
                        if (command.Action == 8)
                        {
                            tls.WriteByte(8);
                            int count = ReadCount(reader, feedback);
                            if (count > 0)
                            {
                                var project = Text(reader);
                                var names = new string[count];
                                for (int i = 0; i < count; i++) names[i] = Text(reader);
                                showClips(project, names);
                            }
                        }
                        else if (command.Destination != null)
                        {
                            bool selected = command.Action == 6;
                            if (command.Action == 9)
                                tls.Write(new byte[] { 9, (byte)(command.X >> 8), (byte)command.X }, 0, 3);
                            else tls.WriteByte(selected ? (byte)6 : (byte)5);
                            var folder = ReceiveProject(reader, command.Destination, feedback, command.Action == 9);
                            // Confirm only after ReceiveProject has committed the entire folder.
                            if (folder != null && selected) tls.WriteByte(7);
                            if (folder != null && saved != null) saved(folder);
                        }
                        else
                        {
                            var packet = command.Action == 3
                                ? new[] { (byte)4, command.Action, (byte)(command.X >> 8), (byte)command.X,
                                    (byte)(command.Y >> 8), (byte)command.Y }
                                : new[] { (byte)4, command.Action };
                            tls.Write(packet, 0, packet.Length);
                            if (feedback != null) feedback(Text(reader));
                            else Text(reader);
                        }
                    }

                    var elapsed = System.Diagnostics.Stopwatch.StartNew();
                    tls.WriteByte(remote && showPreview != null && !showPreview() ? (byte)3 : (byte)2);
                    var info = Text(reader);
                    if (onStatus != null) onStatus(elapsed);
                    client.ReceiveTimeout = 15000;
                    var jpeg = ReadBlock(reader, 2 * 1024 * 1024);
                    remote = info.EndsWith(RemoteMarker, StringComparison.Ordinal);
                    showFrame(info, jpeg);
                }
            }
        }
    }
    internal const string RemoteMarker = "   |   CC_REMOTE_1";

    private static string Text(BinaryReader reader)
    {
        return Encoding.UTF8.GetString(ReadBlock(reader, 2048));
    }

    internal static string SafeName(string name)
    {
        var result = new StringBuilder();
        foreach (char value in name)
        {
            if (result.Length >= 80) break;
            result.Append(char.IsLetterOrDigit(value) || value == ' ' || value == '_' || value == '-' || value == '.'
                ? value : '_');
        }
        var safe = result.ToString().Trim().Trim('.');
        return safe.Length == 0 ? "Project" : safe;
    }

    private static int ReadCount(BinaryReader reader, Action<string> feedback)
    {
        int count = IPAddress.NetworkToHostOrder(reader.ReadInt32());
        if (count == -1)
        {
            var error = Text(reader);
            if (feedback != null) feedback(error);
            return -1;
        }
        if (count <= 0 || count > 10000) throw new InvalidDataException("Invalid project size.");
        return count;
    }

    internal static string ReceiveProject(BinaryReader reader, string destination, Action<string> feedback, bool single)
    {
        int count = ReadCount(reader, feedback);
        if (count == -1) return null;
        if (single && count != 1) throw new InvalidDataException("Expected one clip.");
        var project = SafeName(Text(reader));
        var suffix = DateTime.Now.ToString("yyyyMMdd-HHmmss") + "-" + Guid.NewGuid().ToString("N").Substring(0, 8);
        var folder = Path.Combine(destination, project + "-" + suffix);
        var staging = Path.Combine(destination, ".CreatorCamera-" + suffix + ".partial");
        Directory.CreateDirectory(staging);
        var buffer = new byte[128 * 1024];
        try
        {
            for (int index = 1; index <= count; index++)
            {
                var name = SafeName(Path.GetFileNameWithoutExtension(Text(reader)));
                long remaining = IPAddress.NetworkToHostOrder(reader.ReadInt64());
                if (remaining <= 0) throw new InvalidDataException("Invalid clip size.");
                string path = Path.Combine(staging, index.ToString("D4") + "-" + name + ".mp4");
                var markers = MarkerPath(name);
                if (File.Exists(markers)) File.Copy(markers, path + ".markers");
                var progress = System.Diagnostics.Stopwatch.StartNew();
                long received = 0;
                using (var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write))
                {
                    while (remaining > 0)
                    {
                        int read = reader.Read(buffer, 0, (int)Math.Min(buffer.Length, remaining));
                        if (read <= 0) throw new EndOfStreamException("The clip transfer was interrupted.");
                        file.Write(buffer, 0, read);
                        remaining -= read;
                        received += read;
                        if (feedback != null && (progress.ElapsedMilliseconds >= 500 || remaining == 0))
                        {
                            feedback(String.Format("Copying clip {0} of {1}  ·  {2:P0}",
                                index, count, (double)received / (received + (double)remaining)));
                            progress.Restart();
                        }
                    }
                }
            }
            Directory.Move(staging, folder);
            return folder;
        }
        catch
        {
            try { Directory.Delete(staging, true); }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
            throw;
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
    private readonly object requestLock = new object();
    private MonitorRequest pending;
    private volatile bool previewEnabled = true;
    private bool remoteAvailable;
    private bool transferring;
    private string liveTake;
    private long liveMillis;
    private bool marking;
    private System.Diagnostics.Stopwatch sampleAge;
    private int selectedCount;
    private string lastExport;
    private string remoteNotice;
    private DateTime noticeUntil;
    private readonly Panel remoteControls = new Panel();
    private readonly Button record = new Button();
    private readonly Button focus = new Button();
    private readonly Button phonePreview = new Button();
    private readonly Button previewToggle = new Button();
    private readonly Button export = new Button();
    private readonly Button copyClip = new Button();
    private readonly Button openExport = new Button();
    private readonly Button playCopy = new Button();
    private readonly Button stop = new Button();
    private static readonly PrivateFontCollection inter = new PrivateFontCollection();
    private static FontFamily interRegular;
    private static FontFamily interSemibold;

    [DllImport("gdi32.dll")]
    private static extern IntPtr AddFontMemResourceEx(IntPtr bytes, uint length, IntPtr reserved, ref uint count);

    private static Font StudioFont(float size, bool bold = false)
    {
        var family = bold ? interSemibold ?? interRegular : interRegular;
        if (family != null)
        {
            try
            {
                var font = new Font(family, size);
                try { font.GetHeight(); }
                catch { font.Dispose(); throw; }
                return font;
            }
            catch (ArgumentException) { }
        }
        return new Font("Segoe UI", size, bold ? FontStyle.Bold : FontStyle.Regular);
    }

    private static void LoadStudioFont()
    {
        if (Environment.OSVersion.Platform != PlatformID.Win32NT) return;
        foreach (string name in new[] { "Inter-Regular.ttf", "Inter-Semibold.ttf" })
        using (var stream = typeof(CreatorMonitor).Assembly.GetManifestResourceStream(name))
        {
            if (stream == null) continue;
            using (var data = new MemoryStream())
            {
                stream.CopyTo(data);
                var bytes = data.ToArray();
                IntPtr memory = Marshal.AllocHGlobal(bytes.Length);
                Marshal.Copy(bytes, 0, memory, bytes.Length);
                uint count = 0;
                if (AddFontMemResourceEx(memory, (uint)bytes.Length, IntPtr.Zero, ref count) == IntPtr.Zero)
                {
                    Marshal.FreeHGlobal(memory);
                    continue;
                }
                // Keep the embedded font registered for GDI and GDI+ for this process.
                try { inter.AddMemoryFont(memory, bytes.Length); }
                catch (ArgumentException) { }
            }
        }
        foreach (var family in inter.Families)
        {
            if (family.Name.IndexOf("Semi", StringComparison.OrdinalIgnoreCase) >= 0) interSemibold = family;
            else if (family.Name.StartsWith("Inter", StringComparison.OrdinalIgnoreCase)) interRegular = family;
        }
    }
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
        item.Font = StudioFont(size, bold);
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
        Application.SetCompatibleTextRenderingDefault(true);
        LoadStudioFont();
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
        Text = "Creator Camera   /   Studio Monitor   0.7.3";
        AutoScaleDimensions = new SizeF(96f,96f);
        AutoScaleMode = AutoScaleMode.Dpi;
        BackColor = dark;
        ForeColor = Color.WhiteSmoke;
        MinimumSize = new Size(840,530);
        ClientSize = new Size(1180,730);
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

        Place(controls,mirror,"  Mirror on this PC",25,342,235,32,10,false);
        Place(controls,copy,"Copy connection details",24,380,238,36,10,false);
        Place(controls,remoteControls,"",24,386,238,250,10,false);
        Place(remoteControls,new Label(),"PHONE CONTROLS",0,0,238,24,9,true);
        Place(remoteControls,record,"Record",0,30,115,40,10,true);
        record.BackColor = amber;
        record.ForeColor = dark;
        record.Click += delegate { Queue(new MonitorRequest(1)); };
        Place(remoteControls,stop,"Stop",123,30,115,40,10,true);
        stop.Click += delegate { Queue(new MonitorRequest(2)); };
        Place(remoteControls,focus,"Center focus",0,76,115,38,9,false);
        focus.Click += delegate { Queue(new MonitorRequest(3)); };
        Place(remoteControls,previewToggle,"Pause preview",123,76,115,38,9,false);
        previewToggle.Click += delegate {
            previewEnabled = !previewEnabled;
            previewToggle.Text = previewEnabled ? "Pause preview" : "Resume preview";
        };
        Place(remoteControls,phonePreview,"Review on phone",0,120,238,36,9,false);
        phonePreview.Click += delegate { Queue(new MonitorRequest(phonePreview.Text == "Live camera on phone" ? (byte)5 : (byte)4)); };
        Place(remoteControls,copyClip,"Copy a clip",123,120,115,36,9,true);
        copyClip.Visible = false;
        copyClip.Click += delegate { Queue(new MonitorRequest(8)); };
        Place(remoteControls,export,"Copy active project",0,162,238,36,10,true);
        export.Click += delegate { ChooseExportFolder(); };
        Place(remoteControls,openExport,"Open folder",0,204,115,36,9,false);
        Place(remoteControls,playCopy,"Play on PC",123,204,115,36,9,false);
        playCopy.Click += delegate {
            using (var picker = new OpenFileDialog())
            {
                picker.Title = "Play a copied clip";
                picker.InitialDirectory = lastExport;
                picker.Filter = "MP4 video (*.mp4)|*.mp4";
                picker.RestoreDirectory = true;
                if (picker.ShowDialog(this) != DialogResult.OK) return;
                if (!String.Equals(Path.GetExtension(picker.FileName), ".mp4", StringComparison.OrdinalIgnoreCase))
                {
                    SetNotice("Select an MP4 clip to play.");
                    return;
                }
                try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(picker.FileName) {
                    UseShellExecute = true, Verb = "open"
                }); }
                catch (System.ComponentModel.Win32Exception) { SetNotice("Could not open the clip. Check the Windows MP4 player."); }
            }
        };
        openExport.Click += delegate {
            try { System.Diagnostics.Process.Start("explorer.exe", "\"" + lastExport + "\""); }
            catch (System.ComponentModel.Win32Exception) { SetNotice(lastExport); }
        };
        remoteControls.Visible = false;
        copy.Click += delegate {
            try { Clipboard.SetText(diagnostic); copy.Text = "Copied"; }
            catch (System.Runtime.InteropServices.ExternalException) { copy.Text = "Clipboard busy · retry"; }
        };
        top.Dock = DockStyle.Top;
        top.Height = 68;
        top.Width = ClientSize.Width-controls.Width;
        Place(top,phase,"SETUP",24,13,285,42,10,true);
        phase.ForeColor = amber;
        var blur = new Button();
        Place(top,blur,"First Cut  /  Blur",top.Width-343,15,156,38,10,true);
        blur.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        blur.Click += EditBlur;
        var full = new Button();
        Place(top,full,"Full screen   F11",top.Width-177,15,153,38,10,false);
        full.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        full.Click += delegate { ToggleFullScreen(); };
        status.Dock = DockStyle.Bottom;
        status.Height = 52;
        status.Font = StudioFont(10);
        status.TextAlign = ContentAlignment.MiddleCenter;
        status.ForeColor = secondary;
        preview.Dock = DockStyle.Fill;
        preview.SizeMode = PictureBoxSizeMode.Zoom;
        preview.BackColor = Color.Black;
        preview.MouseClick += FocusOnPreview;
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
        KeyUp += (sender, e) => { if (e.KeyCode == Keys.M) marking = false; };
        Deactivate += delegate { marking = false; };
        KeyDown += (sender, e) => {
            if (e.KeyData == Keys.M && active != null && !address.Focused)
            {
                e.Handled = true;
                if (marking) return;
                marking = true;
                if (liveTake == null || transferring || sampleAge.ElapsedMilliseconds > 750)
                {
                    SetNotice("Wait for the phone recording clock before marking.");
                    return;
                }
                try {
                    var file = MonitorProtocol.MarkerPath(liveTake);
                    Directory.CreateDirectory(Path.GetDirectoryName(file));
                    long end = liveMillis + sampleAge.ElapsedMilliseconds;
                    File.AppendAllText(file, end.ToString() + Environment.NewLine);
                    SetNotice(String.Format("Flagged   {0:0.0} – {1:0.0} s", Math.Max(0, end-5000)/1000.0, end/1000.0));
                    noticeUntil = DateTime.UtcNow.AddSeconds(2);
                }
                catch (IOException error) { SetNotice(error.Message); }
                catch (UnauthorizedAccessException error) { SetNotice(error.Message); }
            }
            if (e.KeyCode == Keys.F11 || (fullScreen && e.KeyCode == Keys.Escape)) ToggleFullScreen();
        };
        FormClosed += delegate { Disconnect("Disconnected"); };
    }

    internal string ReadTakeClock(string info, System.Diagnostics.Stopwatch frameAge, long latency)
    {
        liveTake = null;
        const string clock = "   |   CC_TAKE ";
        int clockAt = info.LastIndexOf(clock, StringComparison.Ordinal);
        if (clockAt >= 0 && info.StartsWith("REC "))
        {
            var fields = info.Substring(clockAt + clock.Length).Split(' ');
            if (fields.Length == 2 && fields[0].StartsWith("Scene_") &&
                fields[0] == MonitorProtocol.SafeName(fields[0]) && Int64.TryParse(fields[1], out liveMillis)
                && liveMillis >= 0 && liveMillis < Int32.MaxValue)
            {
                liveTake = fields[0];
                liveMillis += latency;
                sampleAge = frameAge;
                info = info.Substring(0, clockAt) + "   |   M · Flag last 5s";
            }
        }
        return info;
    }

    private void EditBlur(object sender, EventArgs e)
    {
        var root = Application.StartupPath;
        var python = Path.Combine(root, @"blur\Scripts\pythonw.exe");
        var editor = Path.Combine(root, "blur_editor.py");
        if (!File.Exists(editor) || !File.Exists(Path.Combine(root, "first_cut.py")) ||
            !File.Exists(python) || !File.Exists(Path.Combine(root, @"blur\portrait.pt")))
        {
            MessageBox.Show(this, "Extract the Windows ZIP and run setup_blur.py once with Python 3.12. " +
                "First Cut requires an NVIDIA RTX GPU and about 10 GB of free space.", "First Cut");
            return;
        }
        using (var picker = new OpenFileDialog())
        {
            picker.Title = "First Cut  /  Open a recording";
            picker.Filter = "MP4 video (*.mp4)|*.mp4";
            picker.InitialDirectory = lastExport;
            picker.RestoreDirectory = true;
            if (picker.ShowDialog(this) != DialogResult.OK) return;
            try {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(python,
                    "-I \"" + editor + "\" \"" + picker.FileName + "\"") { UseShellExecute = false });
            }
            catch (System.ComponentModel.Win32Exception error) { MessageBox.Show(this, error.Message, "Background blur"); }
        }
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
        liveTake = null;
        var client = active;
        lock (requestLock)
        {
            active = null;
            pending = null;
        }
        remoteAvailable = transferring = false;
        selectedCount = 0;
        remoteControls.Visible = false;
        previewEnabled = true;
        previewToggle.Text = "Pause preview";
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
        lock (requestLock) active = client;
        remoteNotice = null;
        noticeUntil = DateTime.MinValue;
        connect.Text = "Disconnect";
        wifi.Enabled = hotspot.Enabled = address.Enabled = false;
        Screen("01    NETWORK", "Reaching your phone",ip.ToString());
        status.Text = "Connecting";
        new Thread(() => Receive(client, ip)) { IsBackground = true }.Start();
    }

    private void SetNotice(string message)
    {
        remoteNotice = message;
        noticeUntil = DateTime.UtcNow.AddSeconds(7);
        status.Text = message;
    }

    private void Queue(MonitorRequest request)
    {
        if (!remoteAvailable || transferring || active == null) return;
        lock (requestLock)
        {
            if (pending != null) return;
            pending = request;
        }
        if (request.Destination != null || request.Action == 8)
        {
            transferring = true;
            SetNotice(request.Action == 8 ? "Loading clips…" : "Preparing transfer…");
            UpdateRemoteButtons(false, false, false);
        }
    }

    private void ChooseClip(string project, string[] names)
    {
        using (var dialog = new Form { Text = "Copy a clip — " + project, ClientSize = new Size(480, 340),
            StartPosition = FormStartPosition.CenterParent, MinimizeBox = false, MaximizeBox = false,
            FormBorderStyle = FormBorderStyle.FixedDialog })
        {
            var list = new ListBox { Dock = DockStyle.Fill, HorizontalScrollbar = true, Font = StudioFont(10, false) };
            list.Items.AddRange(names);
            var copy = new Button { Text = "Choose folder…", Dock = DockStyle.Bottom, Height = 40,
                DialogResult = DialogResult.OK, Enabled = false };
            list.SelectedIndexChanged += delegate { copy.Enabled = list.SelectedIndex >= 0; };
            dialog.Controls.Add(list);
            dialog.Controls.Add(copy);
            dialog.AcceptButton = copy;
            if (dialog.ShowDialog(this) == DialogResult.OK && list.SelectedIndex >= 0)
                ChooseExportFolder(list.SelectedIndex);
        }
    }

    private void ChooseExportFolder(int clipIndex = -1)
    {
        var client = active;
        int count = selectedCount;
        using (var picker = new FolderBrowserDialog())
        {
            picker.Description = clipIndex >= 0 ? "Choose where to save this clip." : count > 0
                ? String.Format("Save {0} selected clips from Android to this folder.", count)
                : "Choose where to save all clips in the active project on Android.";
            picker.ShowNewFolderButton = true;
            if (picker.ShowDialog(this) == DialogResult.OK && active == client)
                Queue(clipIndex >= 0 ? new MonitorRequest(9, (ushort)clipIndex, destination: picker.SelectedPath)
                    : new MonitorRequest(count > 0 ? (byte)6 : (byte)0, destination: picker.SelectedPath));
        }
    }

    private void FocusOnPreview(object sender, MouseEventArgs e)
    {
        var frame = preview.Image;
        if (e.Button != MouseButtons.Left || frame == null || !previewEnabled || setup.Visible) return;
        float scale = Math.Min((float)preview.ClientSize.Width / frame.Width,
            (float)preview.ClientSize.Height / frame.Height);
        if (scale <= 0) return;
        float width = frame.Width * scale, height = frame.Height * scale;
        float x = (e.X - (preview.ClientSize.Width - width) / 2) / width;
        float y = (e.Y - (preview.ClientSize.Height - height) / 2) / height;
        if (x < 0 || x > 1 || y < 0 || y > 1) return;
        if (mirror.Checked) x = 1 - x;
        Queue(new MonitorRequest(3, (ushort)(x * 65535), (ushort)(y * 65535)));
    }

    private void UpdateRemoteButtons(bool taking, bool saving, bool reviewing)
    {
        record.Enabled = !transferring && !taking && !saving && !reviewing;
        stop.Enabled = !transferring && taking && !saving;
        focus.Enabled = !transferring && !reviewing;
        phonePreview.Enabled = !transferring && !taking && !saving;
        phonePreview.Text = reviewing ? "Live camera on phone" : "Review on phone";
        previewToggle.Enabled = !transferring;
        export.Text = selectedCount > 0 ? String.Format("Copy selected ({0})", selectedCount) : "Copy active project";
        export.Enabled = !transferring && !taking && !saving;
        copyClip.Enabled = export.Enabled && selectedCount == 0;
        openExport.Enabled = lastExport != null;
        playCopy.Enabled = lastExport != null;
    }

    private void Receive(TcpClient client, IPAddress ip)
    {
        int stage = 0;
        try
        {
            System.Diagnostics.Stopwatch frameAge = null;
            long latency = 0;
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
                    liveTake = null;
                    remoteAvailable = info.EndsWith(MonitorProtocol.RemoteMarker, StringComparison.Ordinal);
                    if (remoteAvailable)
                    {
                        info = info.Substring(0, info.Length - MonitorProtocol.RemoteMarker.Length);
                        const string marker = "   |   CC_PICK_";
                        int position = info.LastIndexOf(marker, StringComparison.Ordinal);
                        selectedCount = 0;
                        int count;
                        if (position >= 0 && Int32.TryParse(info.Substring(position + marker.Length), out count)
                            && count > 0 && count <= 10000)
                        {
                            selectedCount = count;
                            info = info.Substring(0, position);
                        }
                        const string clipsMarker = "   |   CC_CLIPS_1";
                        bool canList = info.EndsWith(clipsMarker, StringComparison.Ordinal);
                        if (canList) info = info.Substring(0, info.Length - clipsMarker.Length);
                        info = ReadTakeClock(info, frameAge, latency);
                        copyClip.Visible = canList;
                        phonePreview.Width = canList ? 115 : 238;
                        if (transferring) transferring = false;
                        remoteControls.Visible = true;
                        UpdateRemoteButtons(info.StartsWith("REC ") || info.StartsWith("Countdown ") ||
                            info.StartsWith("Starting"), info.StartsWith("Saving"), info.StartsWith("Reviewing clip"));
                    }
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
                    if (frame == null)
                    {
                        if (!previewEnabled)
                            Screen("CONNECTED", "Preview paused", "Use Resume preview to show the live camera.");
                        else if (info.StartsWith("Reviewing clip"))
                            Screen("CONNECTED", "Reviewing on phone", "Use Live camera on phone to return to the viewfinder.");
                        else Screen("CONNECTED", "Waiting for camera", "Keep Creator Camera in the foreground.");
                    }
                    else {
                        phase.Text = info.StartsWith("REC ") ? "RECORDING" : "LIVE PREVIEW";
                        phase.ForeColor = info.StartsWith("REC ") ? Color.Salmon : Color.FromArgb(90,218,174);
                    }
                    status.Text = DateTime.UtcNow < noticeUntil ? remoteNotice : info;
                    status.ForeColor = info.StartsWith("REC ") ? Color.Salmon : Color.WhiteSmoke;
                }), () => Invoke((Action)delegate {
                    if (active != client) return;
                    stage = 1;
                    Screen("02    SECURITY", "Securing preview", "Phone reached. Starting encrypted pairing…");
                }), () => {
                    lock (requestLock)
                    {
                        if (active != client) return null;
                        var next = pending;
                        pending = null;
                        return next;
                    }
                }, () => previewEnabled,
                message => Invoke((Action)delegate {
                    if (active == client) SetNotice(message);
                }),
                folder => Invoke((Action)delegate {
                    if (active != client) return;
                    lastExport = folder;
                    SetNotice("Copy saved  ·  " + folder);
                }),
                (project, names) => BeginInvoke((Action)delegate {
                    if (active != client) return;
                    transferring = false;
                    noticeUntil = DateTime.MinValue;
                    ChooseClip(project, names);
                }), elapsed => {
                    // Approximate one-way latency, then include JPEG download and UI queue time.
                    latency = elapsed.ElapsedMilliseconds / 2;
                    frameAge = System.Diagnostics.Stopwatch.StartNew();
                });
        }
        catch (Exception exception)
        {
            var cause = exception.GetBaseException();
            var titles = new[] { "Phone unreachable", "Secure pairing failed", "Approval ended", "Preview paused" };
            var help = new[] {
                "Check that PC monitor is on and the IP matches. Guest Wi-Fi may block local devices.",
                "The phone answered but TLS did not finish. Update both apps to 0.5.0 or later. Restart PC monitor and try again.",
                "Reconnect and approve the matching code on the phone within 45 seconds.",
                "Check the network and keep Creator Camera open, then reconnect."
            };
            try
            {
                BeginInvoke((Action)delegate {
                    if (active != client) return;
                    bool failedTransfer = transferring;
                    Disconnect(help[stage]);
                    Screen("CONNECTION   /   E0" + (stage+1), titles[stage], help[stage]);
                    phase.ForeColor = Color.Salmon;
                    diagnostic = "Monitor 0.7.3 | " + titles[stage] + " | " + ip + ":49531 | " + cause.GetType().Name + " | " + cause.Message;
                    copy.Text = "Copy connection details";
                    copy.Visible = true;
                    status.Text = failedTransfer ? "Project copy interrupted. Reconnect and retry." :
                        ip + "   /   " + cause.GetType().Name;
                    connect.Text = "Retry";
                });
            }
            catch (InvalidOperationException) { }
        }
        finally { client.Close(); }
    }
}
