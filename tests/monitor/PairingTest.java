import com.creatorcamera.MonitorTls;
import java.io.*;
import java.net.*;
import java.security.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

// Run on a desktop JVM with the compiled app classes, OkHttp TLS, Okio,
// Kotlin stdlib and optionally Conscrypt. Pass the viewer test launch command.
class PairingTest {
    public static void main(String[] command) throws Exception {
        if (Boolean.getBoolean("conscrypt")) {
            Security.insertProviderAt((Provider)Class.forName("org.conscrypt.Conscrypt")
                .getMethod("newProvider").invoke(null), 1);
        }
        MonitorTls tls = new MonitorTls();
        try (SSLServerSocket listener = tls.listen((Inet4Address)InetAddress.getByName("127.0.0.1"), 49531)) {
            listener.setSoTimeout(8000);
            String prior = null;
            for (int i = 0; i < 2; i++) {
                Process viewer = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
                try (SSLSocket socket = (SSLSocket)listener.accept();
                     BufferedReader output = new BufferedReader(new InputStreamReader(viewer.getInputStream()))) {
                    String code = tls.pair(socket);
                    if (!code.equals(output.readLine()) || code.equals(prior)) throw new AssertionError("Pairing code");
                    prior = code;
                    System.out.println(socket.getClass().getName()+" "+socket.getSession().getCipherSuite());
                    DataOutputStream data = new DataOutputStream(socket.getOutputStream());
                    for (String label : new String[]{"Preview", "REC 00:01"}) {
                        if (socket.getInputStream().read() != 2) throw new AssertionError("Frame request");
                        data.writeInt(label.length());
                        data.writeBytes(label);
                        data.writeInt(2);
                        data.writeShort(0xffd8);
                        data.flush();
                    }
                    if (socket.getInputStream().read() != 2) throw new AssertionError("End");
                    socket.close();
                    if (!viewer.waitFor(8, TimeUnit.SECONDS) || viewer.exitValue() != 0 ||
                        !"PASS".equals(output.readLine())) throw new AssertionError("Viewer");
                } finally { viewer.destroyForcibly(); }
            }
        }
    }
}
