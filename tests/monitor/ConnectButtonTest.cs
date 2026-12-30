using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

internal static class ConnectButtonTest
{
    private static T Field<T>(Form viewer, string field)
    {
        return (T)viewer.GetType().GetField(field, BindingFlags.Instance | BindingFlags.NonPublic).GetValue(viewer);
    }

    private static void WaitFor(Func<bool> check, string failure)
    {
        var time = Stopwatch.StartNew();
        do
        {
            Application.DoEvents();
            if (check()) return;
            Thread.Sleep(10);
        } while (time.Elapsed < TimeSpan.FromSeconds(8));
        throw new InvalidOperationException(failure);
    }

    [STAThread]
    private static void Main(string[] args)
    {
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);
        Application.SetCompatibleTextRenderingDefault(true);
        var assembly = Assembly.LoadFrom(Path.GetFullPath(args[0]));
        var type = assembly.GetType("CreatorMonitor", true);
        var loadFont = type.GetMethod("LoadStudioFont", BindingFlags.Static | BindingFlags.NonPublic);
        if (loadFont != null) loadFont.Invoke(null, null);
        using (var viewer = (Form)Activator.CreateInstance(type, true))
        {
            viewer.Show();
            var address = Field<TextBox>(viewer, "address");
            var button = Field<Button>(viewer, "connect");
            var title = Field<Label>(viewer, "heading");
            address.Text = "127.1";
            button.PerformClick();
            if (title.Text != "Check the phone IP" || !address.Enabled)
                throw new InvalidOperationException("Invalid address should leave setup available");

            var server = new TcpListener(IPAddress.Loopback, 49531);
            server.Start();
            try
            {
                address.Text = "127.0.0.1";
                button.PerformClick();
                WaitFor(server.Pending, "Connect did not reach the listening socket");
                using (server.AcceptTcpClient())
                    WaitFor(() => title.Text == "Securing preview", "Connect did not start pairing");
                WaitFor(() => button.Text == "Retry" && address.Enabled, "Pairing failure did not allow retry");
                button.PerformClick();
                WaitFor(server.Pending, "Retry did not reach the listening socket");
                using (server.AcceptTcpClient())
                {
                    WaitFor(() => title.Text == "Securing preview", "Retry did not start pairing");
                    button.PerformClick();
                    if (title.Text != "Camera disconnected" || !address.Enabled)
                        throw new InvalidOperationException("Disconnect did not restore setup");
                }
            }
            finally { server.Stop(); }
            viewer.Close();
        }
        Console.WriteLine("Connect button passed invalid IP, connection, pairing error, retry and disconnect.");
    }
}
