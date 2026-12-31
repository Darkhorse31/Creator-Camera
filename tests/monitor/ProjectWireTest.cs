using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;

internal class ProjectWireTest
{
    public static void Main(string[] args)
    {
        string target = args[0];
        Directory.CreateDirectory(target);
        var jobs = new Queue<MonitorRequest>();
        jobs.Enqueue(new MonitorRequest(1));
        jobs.Enqueue(new MonitorRequest(3, 1234, 5678));
        jobs.Enqueue(new MonitorRequest(2));
        jobs.Enqueue(new MonitorRequest(4));
        jobs.Enqueue(new MonitorRequest(5));
        // Refuse an empty project, copy the project, save a selection and interrupt a final copy.
        jobs.Enqueue(new MonitorRequest(0, destination: target));
        jobs.Enqueue(new MonitorRequest(0, destination: target));
        jobs.Enqueue(new MonitorRequest(6, destination: target));
        jobs.Enqueue(new MonitorRequest(8));
        string single = null;
        string selected = null;
        string exported = null;
        bool refused = false;
        int frames = 0;
        try
        {
            using (var viewer = new TcpClient())
                MonitorProtocol.Receive(viewer, IPAddress.Loopback, Console.WriteLine,
                    (status, jpeg) => {
                        if (!status.EndsWith(MonitorProtocol.RemoteMarker, StringComparison.Ordinal))
                            throw new Exception("Missing capability");
                        frames++;
                    }, pending: () => jobs.Count == 0 ? null : jobs.Dequeue(),
                    showPreview: () => false,
                    feedback: notice => { if (notice == "Empty project") refused = true; },
                    saved: folder => {
                        if (exported == null) exported = folder;
                        else if (selected == null) selected = folder;
                        else single = folder;
                    }, showClips: (project, names) => {
                        if (project != "Session" || names.Length != 2 || names[1] != "Take two.mp4")
                            throw new Exception("Incorrect clip list");
                        jobs.Enqueue(new MonitorRequest(9, 1, destination: target));
                        jobs.Enqueue(new MonitorRequest(0, destination: target));
                    });
        }
        catch (EndOfStreamException) { }
        if (frames != 11 || !refused || jobs.Count != 0 || exported == null)
            throw new Exception("Transfer workflow did not reach all expected states");
        string[] files = Directory.GetFiles(exported, "*.mp4");
        Array.Sort(files);
        var chosen = Directory.GetFiles(selected, "*.mp4");
        if (chosen.Length != 1 || !chosen[0].EndsWith("Scene_2_Take_3.mp4") ||
            !System.Linq.Enumerable.SequenceEqual(File.ReadAllBytes(chosen[0]), new byte[]{0,1,2,3,4}))
            throw new Exception("Selected take changed");
        var clip = Directory.GetFiles(single, "*.mp4");
        if (clip.Length != 1 || !clip[0].EndsWith("Take two.mp4") ||
            !System.Linq.Enumerable.SequenceEqual(File.ReadAllBytes(clip[0]), new byte[]{0,1,2,3,4}))
            throw new Exception("Wrong Windows clip");
        if (Directory.GetDirectories(target).Length != 3 || files.Length != 2)
            throw new Exception("Incomplete copy was left behind");
        var first = File.ReadAllBytes(files[0]);
        var second = File.ReadAllBytes(files[1]);
        if (first.Length != 200003 || second.Length != 5)
            throw new Exception("File size mismatch");
        for (int i = 0; i < first.Length; i++)
            if (first[i] != (byte)(i % 251)) throw new Exception("Clip bytes changed");
        for (int i = 0; i < second.Length; i++)
            if (second[i] != (byte)i) throw new Exception("Clip bytes changed");
        Console.WriteLine("PASS");
    }
}
