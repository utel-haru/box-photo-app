import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.io.*; import java.security.*; import java.security.cert.X509Certificate; import java.util.*;
public class Sign {
  public static void main(String[] a) throws Exception {
    // args: keystore pass alias in out
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (FileInputStream f = new FileInputStream(a[0])) { ks.load(f, a[1].toCharArray()); }
    PrivateKey k = (PrivateKey) ks.getKey(a[2], a[1].toCharArray());
    X509Certificate c = (X509Certificate) ks.getCertificate(a[2]);
    ApkSigner.SignerConfig sc = new ApkSigner.SignerConfig.Builder("relay", k, List.of(c)).build();
    new ApkSigner.Builder(List.of(sc)).setInputApk(new File(a[3])).setOutputApk(new File(a[4]))
      .setV1SigningEnabled(false).setV2SigningEnabled(true).setMinSdkVersion(30).build().sign();
    ApkVerifier.Result r = new ApkVerifier.Builder(new File(a[4])).setMinCheckedPlatformVersion(30).build().verify();
    System.out.println("verified=" + r.isVerified() + " v2=" + r.isVerifiedUsingV2Scheme() + " errors=" + r.getErrors());
  }
}
