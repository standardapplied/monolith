package spike.wire;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** SCRAM-SHA-256 client (RFC 5802, RFC 7677) without channel binding and without SASLprep. */
final class Scram {

  static final String MECHANISM = "SCRAM-SHA-256";
  private static final String GS2_HEADER = "n,,";
  private static final int MIN_ITERATIONS = 4096;
  private static final int MAX_ITERATIONS = 10_000_000;

  private final String password;
  private final String clientNonce;
  private final String clientFirstBare;
  private byte[] expectedServerSignature;
  private boolean verified;

  /** PostgreSQL takes the user from the startup message, so the connection passes an empty one. */
  Scram(String user, String password, String clientNonce) {
    this.password = password;
    this.clientNonce = clientNonce;
    this.clientFirstBare = "n=" + user + ",r=" + clientNonce;
  }

  byte[] clientFirst() {
    return (GS2_HEADER + clientFirstBare).getBytes(UTF_8);
  }

  byte[] clientFinal(String serverFirst) throws ProtocolException {
    String nonce = null;
    String salt = null;
    String iterationText = null;
    for (String attribute : serverFirst.split(",")) {
      if (attribute.startsWith("r=")) {
        nonce = attribute.substring(2);
      } else if (attribute.startsWith("s=")) {
        salt = attribute.substring(2);
      } else if (attribute.startsWith("i=")) {
        iterationText = attribute.substring(2);
      } else if (attribute.startsWith("m=")) {
        throw new ProtocolException("SCRAM server requires an unsupported extension");
      }
    }
    if (nonce == null || salt == null || iterationText == null) {
      throw new ProtocolException("SCRAM server-first message is incomplete");
    }
    if (!nonce.startsWith(clientNonce) || nonce.length() == clientNonce.length()) {
      throw new ProtocolException("SCRAM server nonce does not extend the client nonce");
    }
    int iterations = parseIterations(iterationText);
    byte[] saltBytes = decodeBase64(salt);
    String clientFinalWithoutProof =
        "c=" + Base64.getEncoder().encodeToString(GS2_HEADER.getBytes(UTF_8)) + ",r=" + nonce;
    byte[] authMessage =
        (clientFirstBare + "," + serverFirst + "," + clientFinalWithoutProof).getBytes(UTF_8);
    try {
      byte[] saltedPassword = saltedPassword(password.getBytes(UTF_8), saltBytes, iterations);
      byte[] clientKey = hmac(saltedPassword, "Client Key".getBytes(UTF_8));
      byte[] storedKey = MessageDigest.getInstance("SHA-256").digest(clientKey);
      byte[] proof = hmac(storedKey, authMessage);
      for (int i = 0; i < proof.length; i++) {
        proof[i] ^= clientKey[i];
      }
      expectedServerSignature =
          hmac(hmac(saltedPassword, "Server Key".getBytes(UTF_8)), authMessage);
      return (clientFinalWithoutProof + ",p=" + Base64.getEncoder().encodeToString(proof))
          .getBytes(UTF_8);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  void verifyServerFinal(String serverFinal) throws ProtocolException {
    if (expectedServerSignature == null || !serverFinal.startsWith("v=")) {
      throw new ProtocolException("SCRAM server-final message is out of order or an error");
    }
    byte[] signature = decodeBase64(serverFinal.substring(2).split(",", 2)[0]);
    if (!MessageDigest.isEqual(signature, expectedServerSignature)) {
      throw new ProtocolException("SCRAM server signature does not verify");
    }
    verified = true;
  }

  boolean verified() {
    return verified;
  }

  private static int parseIterations(String text) throws ProtocolException {
    try {
      int iterations = Integer.parseInt(text);
      if (iterations >= MIN_ITERATIONS && iterations <= MAX_ITERATIONS) {
        return iterations;
      }
    } catch (NumberFormatException e) {
      throw new ProtocolException("SCRAM iteration count is not a number");
    }
    throw new ProtocolException("SCRAM iteration count is outside the accepted range: " + text);
  }

  private static byte[] decodeBase64(String text) throws ProtocolException {
    try {
      return Base64.getDecoder().decode(text);
    } catch (IllegalArgumentException e) {
      throw new ProtocolException("SCRAM message carries invalid base64");
    }
  }

  private static byte[] saltedPassword(byte[] password, byte[] salt, int iterations)
      throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(password, "HmacSHA256"));
    mac.update(salt);
    mac.update(new byte[] {0, 0, 0, 1});
    byte[] block = mac.doFinal();
    byte[] result = block.clone();
    for (int i = 1; i < iterations; i++) {
      block = mac.doFinal(block);
      for (int j = 0; j < result.length; j++) {
        result[j] ^= block[j];
      }
    }
    return result;
  }

  private static byte[] hmac(byte[] key, byte[] message) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(message);
  }
}
