import com.creatorcamera.ExportClip;
import com.creatorcamera.MonitorTls;
import com.creatorcamera.ProjectTransfer;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

class ProjectWireTest {
    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void frame(DataOutputStream out) throws IOException {
        ProjectTransfer.INSTANCE.writeText(out, "Preview   |   CC_REMOTE_1");
        out.writeInt(0);
        out.flush();
    }

    public static void main(String[] command) throws Exception {
        MonitorTls tls = new MonitorTls();
        try (SSLServerSocket server = tls.listen((Inet4Address)InetAddress.getByName("127.0.0.1"), 49531)) {
            server.setSoTimeout(8000);
            Process viewer = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (SSLSocket socket = (SSLSocket)server.accept();
                 BufferedReader logs = new BufferedReader(new InputStreamReader(viewer.getInputStream()))) {
                expect(tls.pair(socket).equals(logs.readLine()), "Matching code");
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                expect(in.read() == 2, "First preview");
                frame(out);
                for (int action : new int[]{1,3,2,4,5}) {
                    expect(in.read() == 4 && in.read() == action, "Control action");
                    if (action == 3)
                        expect(in.readUnsignedShort() == 1234 && in.readUnsignedShort() == 5678, "Focus point");
                    ProjectTransfer.INSTANCE.writeText(out, "OK");
                    out.flush();
                    expect(in.read() == 3, "Status-only preview");
                    frame(out);
                }
                expect(in.read() == 5, "First export");
                out.writeInt(-1);
                ProjectTransfer.INSTANCE.writeText(out, "Empty project");
                out.flush();
                expect(in.read() == 3, "Preview after refusal");
                frame(out);

                expect(in.read() == 5, "Second export");
                byte[] first = new byte[200003];
                for (int index = 0; index < first.length; index++) first[index] = (byte)(index % 251);
                byte[] second = new byte[]{0,1,2,3,4};
                ProjectTransfer.INSTANCE.write(out, "../Test project", Arrays.asList(
                    new ExportClip("Take one.mp4", first.length, () -> new ByteArrayInputStream(first)),
                    new ExportClip("Take two.mp4", second.length, () -> new ByteArrayInputStream(second))), () -> false);
                out.flush();
                expect(in.read() == 3, "Preview after successful copy");
                frame(out);

                expect(in.read() == 6, "Selected export");
                List<Integer> progress = new ArrayList<>();
                ProjectTransfer.INSTANCE.write(out, "Selected takes", Collections.singletonList(
                    new ExportClip("Scene_2_Take_3.mp4", second.length, () -> new ByteArrayInputStream(second))),
                    value -> { progress.add(value); return kotlin.Unit.INSTANCE; }, () -> false);
                out.flush();
                expect(progress.equals(Collections.singletonList(99)), "Wait for the viewer before showing 100%");
                expect(in.read() == 7, "Windows confirmed the selected folder");
                expect(in.read() == 3, "Preview after selected copy");
                frame(out);

                expect(in.read() == 8, "List clips");
                out.writeInt(2);
                for (String value : Arrays.asList("Session", "Take one.mp4", "Take two.mp4"))
                    ProjectTransfer.INSTANCE.writeText(out, value);
                out.flush();
                expect(in.read() == 3, "Preview after listing");
                frame(out);
                expect(in.read() == 9 && in.readUnsignedShort() == 1, "Copy second clip");
                ProjectTransfer.INSTANCE.write(out, "Session", Collections.singletonList(
                    new ExportClip("Take two.mp4", second.length, () -> new ByteArrayInputStream(second))), () -> false);
                out.flush();
                expect(in.read() == 3, "Preview after single clip");
                frame(out);

                expect(in.read() == 5, "Interrupted export");
                try {
                    ProjectTransfer.INSTANCE.write(out, "Interrupted", Collections.singletonList(
                        new ExportClip("Interrupted clip.mp4", 100, () -> new ByteArrayInputStream(second))), () -> false);
                    throw new AssertionError("Expected truncated clip to fail");
                } catch (Exception expected) {
                    expect(expected instanceof EOFException, "Expected truncated clip error");
                    out.flush();
                }
                socket.close();
                expect(viewer.waitFor(10, TimeUnit.SECONDS) && viewer.exitValue() == 0 &&
                    "PASS".equals(logs.readLine()), "Viewer verified complete and partial copy");
                System.out.println("Remote record, focus, stop, phone review, live camera, preview pause, project copy and interrupted-copy cleanup passed.");
            } finally { viewer.destroyForcibly(); }
        }
    }
}
