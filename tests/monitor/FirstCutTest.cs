using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Windows.Forms;

internal static class FirstCutTest
{
    private static void WriteName(BinaryWriter writer, string value)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(value);
        writer.Write(IPAddress.HostToNetworkOrder(bytes.Length));
        writer.Write(bytes);
    }

    [STAThread]
    public static void Main(string[] args)
    {
        string take = "Scene_1_Take_1_" + Guid.NewGuid().ToString("N");
        string flags = MonitorProtocol.MarkerPath(take);
        const BindingFlags hidden = BindingFlags.NonPublic | BindingFlags.Instance;
        var type = typeof(CreatorMonitor);
        using (var client = new TcpClient())
        using (var viewer = (CreatorMonitor)Activator.CreateInstance(type, true))
        {
            type.GetField("active", hidden).SetValue(viewer, client);
            foreach (string state in new[] { "Countdown 2", "Starting", "REC 00:01", "REC 00:06", "REC 00:09", "Saving" })
            {
                bool recording = state.StartsWith("REC ");
                var info = recording ? state + "   |   CC_TAKE " + take + " " + (Int32.Parse(state.Substring(7)) * 1000) : state;
                viewer.ReadTakeClock(info, new Stopwatch(), 50);
                foreach (string method in new[] { "OnKeyDown", "OnKeyDown", "OnKeyUp" })
                    typeof(Control).GetMethod(method, hidden).Invoke(viewer, new object[] { new KeyEventArgs(Keys.M) });
            }
        }
        using (var stream = new MemoryStream())
        using (var writer = new BinaryWriter(stream))
        {
            writer.Write(IPAddress.HostToNetworkOrder(2));
            WriteName(writer, "FirstCut");
            foreach (var name in new[] { take, take + "_other" }) {
                WriteName(writer, name + ".mp4");
                writer.Write(IPAddress.HostToNetworkOrder(1L));
                writer.Write((byte)42);
            }
            stream.Position = 0;
            string folder = MonitorProtocol.ReceiveProject(new BinaryReader(stream), args[0], null, false);
            var saved = Directory.GetFiles(folder, "*.markers");
            if (saved.Length != 1 || !saved[0].EndsWith(take + ".mp4.markers") ||
                String.Join(",", File.ReadAllLines(saved[0])) != "1050,6050,9050")
                throw new Exception("Incorrect take or time");
            Console.WriteLine(saved[0]);
        }
        File.Delete(flags);
    }
}
