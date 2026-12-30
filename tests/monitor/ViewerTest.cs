using System;
using System.Net;
using System.Net.Sockets;
using System.IO;
internal class ViewerTest {
    public static void Main() {
        int count = 0;
        using (var viewer = new TcpClient()) {
            try {
                MonitorProtocol.Receive(viewer, IPAddress.Loopback, Console.WriteLine, (label, jpeg) => {
                    if (label != (count == 0 ? "Preview" : "REC 00:01") || jpeg[0] != 255 || jpeg[1] != 216)
                        throw new Exception("Invalid frame");
                    count++;
                });
            } catch (EndOfStreamException) { }
        }
        if (count != 2) throw new Exception("Unexpected frame count");
        Console.WriteLine("PASS");
    }
}
