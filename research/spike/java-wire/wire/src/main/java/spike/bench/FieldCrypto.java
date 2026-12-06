package spike.bench;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM field encryption and the ledger hash, shared by every backend. */
final class FieldCrypto {

  static final int NONCE_BYTES = 12;
  private static final int TAG_BITS = 128;
  private static final String KEY_VARIABLE = "SPIKE_KEY_HEX";
  private static final String SPIKE_ONLY_KEY_SEED = "monolith-spike-not-a-secret";

  private final SecretKeySpec key;
  private final SecureRandom random = new SecureRandom();

  private FieldCrypto(byte[] key) {
    if (key.length != 32) {
      throw new IllegalArgumentException(KEY_VARIABLE + " must be 32 bytes of hex");
    }
    this.key = new SecretKeySpec(key, "AES");
  }

  /** The key comes from SPIKE_KEY_HEX; without it a fixed, public, spike-only key is used. */
  static FieldCrypto fromEnvironment() {
    String hex = System.getenv(KEY_VARIABLE);
    return new FieldCrypto(
        hex == null ? sha256(SPIKE_ONLY_KEY_SEED.getBytes(UTF_8)) : HexFormat.of().parseHex(hex));
  }

  static byte[] associatedData(String tenant, String table, String column, UUID rowId) {
    byte[] prefix = (tenant + table + column).getBytes(UTF_8);
    return ByteBuffer.allocate(prefix.length + 16)
        .put(prefix)
        .putLong(rowId.getMostSignificantBits())
        .putLong(rowId.getLeastSignificantBits())
        .array();
  }

  static byte[] ledgerHash(byte[] previousHash, String tenant, byte[] payload) {
    MessageDigest digest = sha256Digest();
    digest.update(previousHash);
    digest.update(tenant.getBytes(UTF_8));
    return digest.digest(payload);
  }

  byte[] encrypt(byte[] plaintext, byte[] associatedData) {
    try {
      byte[] nonce = new byte[NONCE_BYTES];
      random.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(associatedData);
      byte[] out = new byte[NONCE_BYTES + cipher.getOutputSize(plaintext.length)];
      System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
      cipher.doFinal(plaintext, 0, plaintext.length, out, NONCE_BYTES);
      return out;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-GCM encryption failed", e);
    }
  }

  byte[] decrypt(byte[] stored, byte[] associatedData) throws GeneralSecurityException {
    if (stored.length < NONCE_BYTES + TAG_BITS / 8) {
      throw new GeneralSecurityException("ciphertext is shorter than nonce and tag");
    }
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES));
    cipher.updateAAD(associatedData);
    return cipher.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES);
  }

  private static byte[] sha256(byte[] input) {
    return sha256Digest().digest(input);
  }

  private static MessageDigest sha256Digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
