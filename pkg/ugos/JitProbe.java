import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.SSLContext;

/** Exercises the bundled VM in a separate process, without starting XAS or opening a database. */
public final class JitProbe {
    public static void main(String[] args) throws Exception {
        if (!System.getProperty("java.vm.info", "").contains("mixed mode")) {
            throw new IllegalStateException("JIT unavailable");
        }
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        var key = KeyGenerator.getInstance("AES").generateKey();
        var block = new byte[16 * 1024];
        var iv = new byte[12];
        for (int i = 0; i < 8; i++) {
            iv[11] = (byte) i;
            var spec = new GCMParameterSpec(128, iv);
            cipher.init(Cipher.ENCRYPT_MODE, key, spec);
            var encoded = cipher.doFinal(block);
            cipher.init(Cipher.DECRYPT_MODE, key, spec);
            if (!Arrays.equals(block, cipher.doFinal(encoded))) throw new IllegalStateException();
        }
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, null, null);
        if (tls.createSSLEngine().getEnabledCipherSuites().length == 0) throw new IllegalStateException();
        System.out.println("C1_OK");
    }
}
