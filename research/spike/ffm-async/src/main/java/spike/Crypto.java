package spike;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class Crypto {

  private static final int NONCE_BYTES = 12;
  private static final int TAG_BITS = 128;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final SecretKey KEY = loadKey();

  private Crypto() {}

  static byte[] encrypt(byte[] associatedData, byte[] plaintext) {
    byte[] nonce = new byte[NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, KEY, new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(associatedData);
      byte[] sealed = new byte[NONCE_BYTES + cipher.getOutputSize(plaintext.length)];
      System.arraycopy(nonce, 0, sealed, 0, NONCE_BYTES);
      cipher.doFinal(plaintext, 0, plaintext.length, sealed, NONCE_BYTES);
      return sealed;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-256-GCM encryption failed", e);
    }
  }

  static Optional<byte[]> decrypt(byte[] associatedData, byte[] sealed) {
    if (sealed.length < NONCE_BYTES + TAG_BITS / 8) {
      return Optional.empty();
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, KEY, new GCMParameterSpec(TAG_BITS, sealed, 0, NONCE_BYTES));
      cipher.updateAAD(associatedData);
      return Optional.of(cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES));
    } catch (GeneralSecurityException e) {
      return Optional.empty();
    }
  }

  static byte[] associatedData(String tenant, String table, String column, UUID rowId) {
    byte[] prefix = (tenant + table + column).getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(prefix.length + 16)
        .put(prefix)
        .putLong(rowId.getMostSignificantBits())
        .putLong(rowId.getLeastSignificantBits())
        .array();
  }

  static byte[] ledgerHash(byte[] previousHash, String tenant, byte[] payload) {
    MessageDigest digest = sha256();
    digest.update(previousHash);
    digest.update(tenant.getBytes(StandardCharsets.UTF_8));
    return digest.digest(payload);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static SecretKey loadKey() {
    String hex = System.getenv("SPIKE_KEY");
    byte[] key =
        hex == null
            ? sha256().digest("monolith-spike test key, never a production secret".getBytes(StandardCharsets.UTF_8))
            : HexFormat.of().parseHex(hex);
    if (key.length != 32) {
      throw new IllegalArgumentException("SPIKE_KEY must be 64 hex characters");
    }
    return new SecretKeySpec(key, "AES");
  }
}
