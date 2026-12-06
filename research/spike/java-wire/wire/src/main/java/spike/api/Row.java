package spike.api;

import java.util.UUID;

/** A view of the current row; valid only inside the {@link RowMapper} call that received it. */
public interface Row {

  boolean isNull(int column);

  int getInt(int column);

  long getLong(int column);

  String getString(int column);

  byte[] getBytes(int column);

  UUID getUuid(int column);
}
