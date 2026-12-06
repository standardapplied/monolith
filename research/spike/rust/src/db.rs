use std::fmt;
use std::future::Future;

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use deadpool_postgres::{
    GenericClient, Manager, ManagerConfig, Object, Pool, PoolError, RecyclingMethod, Transaction,
};
use rand::RngCore;
use sha2::{Digest, Sha256};
use tokio_postgres::types::{ToSql, Type};
use tokio_postgres::{NoTls, Row};
use uuid::Uuid;

const NONCE_LEN: usize = 12;

#[derive(Debug)]
pub enum DbError {
    Config(String),
    Pool(String),
    Postgres(tokio_postgres::Error),
    Crypto,
    Integrity(String),
}

pub type DbResult<T> = Result<T, DbError>;

impl fmt::Display for DbError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DbError::Config(m) => write!(f, "configuration: {m}"),
            DbError::Pool(m) => write!(f, "pool: {m}"),
            DbError::Postgres(e) => match (e.as_db_error(), std::error::Error::source(e)) {
                (Some(db), _) => write!(f, "postgres {}: {}", db.code().code(), db.message()),
                (None, Some(cause)) => write!(f, "postgres: {e}: {cause}"),
                (None, None) => write!(f, "postgres: {e}"),
            },
            DbError::Crypto => write!(f, "field decryption or encryption failed"),
            DbError::Integrity(m) => write!(f, "integrity: {m}"),
        }
    }
}

impl std::error::Error for DbError {}

impl From<tokio_postgres::Error> for DbError {
    fn from(e: tokio_postgres::Error) -> Self {
        DbError::Postgres(e)
    }
}

impl From<PoolError> for DbError {
    fn from(e: PoolError) -> Self {
        match e {
            PoolError::Backend(e) => DbError::Postgres(e),
            other => DbError::Pool(other.to_string()),
        }
    }
}

pub struct Sql {
    pub text: &'static str,
    pub types: &'static [Type],
}

pub type Params<'a> = &'a [&'a (dyn ToSql + Sync)];

static SET_TENANT: Sql = Sql {
    text: "SELECT set_config('app.tenant', $1, true)",
    types: &[Type::TEXT],
};
static LOCK_HEAD: Sql = Sql {
    text: "SELECT seq, hash FROM ledger_head WHERE tenant = $1 FOR UPDATE",
    types: &[Type::TEXT],
};
static INSERT_ENTRY: Sql = Sql {
    text: "INSERT INTO ledger (tenant, seq, prev_hash, entry_hash, payload) VALUES ($1, $2, $3, $4, $5)",
    types: &[Type::TEXT, Type::INT8, Type::BYTEA, Type::BYTEA, Type::BYTEA],
};
static UPDATE_HEAD: Sql = Sql {
    text: "UPDATE ledger_head SET seq = $1, hash = $2 WHERE tenant = $3",
    types: &[Type::INT8, Type::BYTEA, Type::TEXT],
};

pub struct Db {
    pool: Pool,
    pub cipher: FieldCipher,
    pub pipeline_tx: bool,
}

impl Db {
    pub fn connect(conninfo: &str, pool_size: usize, key: [u8; 32], pipeline_tx: bool) -> DbResult<Db> {
        let config: tokio_postgres::Config = conninfo
            .parse()
            .map_err(|e| DbError::Config(format!("conninfo: {e}")))?;
        let manager = Manager::from_config(
            config,
            NoTls,
            ManagerConfig { recycling_method: RecyclingMethod::Fast },
        );
        let pool = Pool::builder(manager)
            .max_size(pool_size)
            .build()
            .map_err(|e| DbError::Config(e.to_string()))?;
        Ok(Db { pool, cipher: FieldCipher::new(key), pipeline_tx })
    }

    pub async fn client(&self) -> DbResult<Object> {
        Ok(self.pool.get().await?)
    }

    pub async fn transaction<T>(
        &self,
        tenant: Option<&str>,
        body: impl AsyncFnOnce(&Transaction<'_>) -> DbResult<T>,
    ) -> DbResult<T> {
        let mut client = self.client().await?;
        let tx = client.transaction().await?;
        if let Some(tenant) = tenant {
            query_one(&tx, &SET_TENANT, &[&tenant]).await?;
        }
        let out = body(&tx).await?;
        tx.commit().await?;
        Ok(out)
    }

    pub async fn pair<A, B>(
        &self,
        first: impl Future<Output = DbResult<A>>,
        second: impl Future<Output = DbResult<B>>,
    ) -> DbResult<(A, B)> {
        if self.pipeline_tx {
            futures_util::future::try_join(first, second).await
        } else {
            Ok((first.await?, second.await?))
        }
    }
}

pub async fn query_one<C: GenericClient>(client: &C, sql: &Sql, params: Params<'_>) -> DbResult<Row> {
    let statement = client.prepare_typed_cached(sql.text, sql.types).await?;
    Ok(client.query_one(&statement, params).await?)
}

pub async fn query<C: GenericClient>(client: &C, sql: &Sql, params: Params<'_>) -> DbResult<Vec<Row>> {
    let statement = client.prepare_typed_cached(sql.text, sql.types).await?;
    Ok(client.query(&statement, params).await?)
}

pub async fn execute<C: GenericClient>(client: &C, sql: &Sql, params: Params<'_>) -> DbResult<u64> {
    let statement = client.prepare_typed_cached(sql.text, sql.types).await?;
    Ok(client.execute(&statement, params).await?)
}

pub struct FieldCipher(Aes256Gcm);

impl FieldCipher {
    fn new(key: [u8; 32]) -> Self {
        FieldCipher(Aes256Gcm::new(&key.into()))
    }

    pub fn associated_data(tenant: &str, table: &str, column: &str, row_id: &Uuid) -> Vec<u8> {
        [tenant.as_bytes(), table.as_bytes(), column.as_bytes(), row_id.as_bytes()].concat()
    }

    pub fn seal(&self, associated_data: &[u8], plaintext: &[u8]) -> DbResult<Vec<u8>> {
        let mut sealed = vec![0u8; NONCE_LEN];
        rand::rng().fill_bytes(&mut sealed);
        let ciphertext = self
            .0
            .encrypt(Nonce::from_slice(&sealed), Payload { msg: plaintext, aad: associated_data })
            .map_err(|_| DbError::Crypto)?;
        sealed.extend_from_slice(&ciphertext);
        Ok(sealed)
    }

    pub fn open(&self, associated_data: &[u8], sealed: &[u8]) -> DbResult<Vec<u8>> {
        let (nonce, ciphertext) = sealed.split_at_checked(NONCE_LEN).ok_or(DbError::Crypto)?;
        self.0
            .decrypt(Nonce::from_slice(nonce), Payload { msg: ciphertext, aad: associated_data })
            .map_err(|_| DbError::Crypto)
    }
}

pub struct LedgerHead {
    pub seq: i64,
    pub hash: Vec<u8>,
}

pub fn entry_hash(prev_hash: &[u8], tenant: &str, payload: &[u8]) -> [u8; 32] {
    Sha256::new()
        .chain_update(prev_hash)
        .chain_update(tenant.as_bytes())
        .chain_update(payload)
        .finalize()
        .into()
}

pub async fn lock_ledger_head(tx: &Transaction<'_>, tenant: &str) -> DbResult<LedgerHead> {
    let row = query_one(tx, &LOCK_HEAD, &[&tenant]).await?;
    Ok(LedgerHead { seq: row.try_get(0)?, hash: row.try_get(1)? })
}

pub async fn append_ledger_entry(
    db: &Db,
    tx: &Transaction<'_>,
    tenant: &str,
    head: &LedgerHead,
    payload: &[u8],
) -> DbResult<()> {
    let seq = head.seq + 1;
    let hash = entry_hash(&head.hash, tenant, payload);
    db.pair(
        execute(tx, &INSERT_ENTRY, &[&tenant, &seq, &head.hash, &hash.as_slice(), &payload]),
        execute(tx, &UPDATE_HEAD, &[&seq, &hash.as_slice(), &tenant]),
    )
    .await?;
    Ok(())
}
