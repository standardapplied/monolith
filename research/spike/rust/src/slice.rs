use std::collections::HashMap;
use std::time::Duration;

use deadpool_postgres::GenericClient;
use futures_util::future::try_join_all;
use rand::rngs::SmallRng;
use rand::{Rng, SeedableRng};
use tokio::time::timeout;
use tokio_postgres::types::{ToSql, Type};
use tokio_postgres::{Row, SimpleQueryMessage};
use uuid::Uuid;

use crate::db::{
    append_ledger_entry, entry_hash, execute, lock_ledger_head, query, query_one, Db, DbError,
    DbResult, FieldCipher, Sql,
};

pub const WORLD_ROWS: i32 = 10_000;
pub const TENANTS: u32 = 64;
const CANCEL_WITHIN_MICROS: u64 = 3_000;
const ZERO_HASH: [u8; 32] = [0; 32];

static POINT: Sql = Sql {
    text: "SELECT id, randomnumber FROM world WHERE id = $1",
    types: &[Type::INT4],
};
static UPDATE_WORLD: Sql = Sql {
    text: "UPDATE world SET randomnumber = $1 WHERE id = $2",
    types: &[Type::INT4, Type::INT4],
};
static INSERT_PATIENT: Sql = Sql {
    text: "INSERT INTO patient (id, tenant, name, ssn) VALUES ($1, $2, $3, $4)",
    types: &[Type::UUID, Type::TEXT, Type::TEXT, Type::BYTEA],
};
static CURRENT_TENANT: Sql = Sql {
    text: "SELECT current_setting('app.tenant', true)",
    types: &[],
};
static LEDGER_OF_TENANT: Sql = Sql {
    text: "SELECT seq, prev_hash, entry_hash, payload FROM ledger WHERE tenant = $1 ORDER BY seq",
    types: &[Type::TEXT],
};
static HEAD_OF_TENANT: Sql = Sql {
    text: "SELECT seq, hash FROM ledger_head WHERE tenant = $1",
    types: &[Type::TEXT],
};
static PATIENT_SAMPLE: Sql = Sql {
    text: "SELECT id, tenant, ssn FROM patient LIMIT 500",
    types: &[],
};

const SCHEMA: &str = "
DROP TABLE IF EXISTS world, patient, ledger_head, ledger;
CREATE TABLE world (id int PRIMARY KEY, randomnumber int NOT NULL);
CREATE TABLE patient (id uuid PRIMARY KEY, tenant text NOT NULL, name text NOT NULL, ssn bytea NOT NULL);
CREATE TABLE ledger_head (tenant text PRIMARY KEY, seq bigint NOT NULL, hash bytea NOT NULL);
CREATE TABLE ledger (tenant text NOT NULL, seq bigint NOT NULL, prev_hash bytea NOT NULL,
                     entry_hash bytea NOT NULL, payload bytea NOT NULL, PRIMARY KEY (tenant, seq));
INSERT INTO world SELECT g, 1 + floor(random() * 10000)::int FROM generate_series(1, 10000) g;
INSERT INTO ledger_head SELECT 't' || lpad(g::text, 2, '0'), 0, decode(repeat('00', 32), 'hex')
  FROM generate_series(0, 63) g;
ANALYZE;
";

pub fn tenant_name(index: u32) -> String {
    format!("t{index:02}")
}

fn world_row(row: &Row) -> DbResult<(i32, i32)> {
    Ok((row.try_get(0)?, row.try_get(1)?))
}

pub async fn setup(db: &Db) -> DbResult<()> {
    Ok(db.client().await?.batch_execute(SCHEMA).await?)
}

pub async fn point(db: &Db, id: i32) -> DbResult<(i32, i32)> {
    let client = db.client().await?;
    world_row(&query_one(&client, &POINT, &[&id]).await?)
}

pub async fn multi20(db: &Db, ids: &[i32; 20]) -> DbResult<Vec<(i32, i32)>> {
    let client = db.client().await?;
    let statement = client.prepare_typed_cached(POINT.text, POINT.types).await?;
    try_join_all(ids.iter().map(|id| {
        let (client, statement) = (&client, &statement);
        async move { world_row(&client.query_one(statement, &[id as &(dyn ToSql + Sync)]).await?) }
    }))
    .await
}

pub async fn update(db: &Db, id: i32, new_number: i32) -> DbResult<()> {
    db.transaction(None, async |tx| {
        let (row, updated) = db
            .pair(
                query_one(tx, &POINT, &[&id]),
                execute(tx, &UPDATE_WORLD, &[&new_number, &id]),
            )
            .await?;
        world_row(&row)?;
        expect(updated == 1, || format!("update of world {id} changed {updated} rows"))
    })
    .await
}

pub async fn regulated(db: &Db, tenant: &str, name: &str, ssn: &str) -> DbResult<()> {
    let id = Uuid::new_v4();
    let sealed = db.cipher.seal(
        &FieldCipher::associated_data(tenant, "patient", "ssn", &id),
        ssn.as_bytes(),
    )?;
    let payload = [b"patient-created:".as_slice(), id.as_bytes()].concat();
    db.transaction(Some(tenant), async |tx| {
        let (_, head) = db
            .pair(
                execute(tx, &INSERT_PATIENT, &[&id, &tenant, &name, &sealed]),
                lock_ledger_head(tx, tenant),
            )
            .await?;
        append_ledger_entry(db, tx, tenant, &head, &payload).await
    })
    .await
}

pub fn random_ssn(rng: &mut SmallRng) -> String {
    format!(
        "{:03}-{:02}-{:04}",
        rng.random_range(1..900),
        rng.random_range(1..100),
        rng.random_range(1..10_000)
    )
}

fn expect(condition: bool, message: impl FnOnce() -> String) -> DbResult<()> {
    if condition { Ok(()) } else { Err(DbError::Integrity(message())) }
}

pub async fn verify_reads(db: &Db) -> DbResult<()> {
    let client = db.client().await?;
    let mut stored = HashMap::new();
    for message in client.simple_query("SELECT id, randomnumber FROM world").await? {
        if let SimpleQueryMessage::Row(row) = message {
            let parse = |column: usize| {
                row.get(column)
                    .and_then(|text| text.parse::<i32>().ok())
                    .ok_or_else(|| DbError::Integrity(format!("world column {column} is not an int")))
            };
            stored.insert(parse(0)?, parse(1)?);
        }
    }
    drop(client);
    expect(stored.len() == WORLD_ROWS as usize, || format!("world has {} rows", stored.len()))?;

    let mut rng = SmallRng::seed_from_u64(7);
    let matches = |(id, number): (i32, i32), asked: i32| id == asked && stored.get(&id) == Some(&number);
    for _ in 0..200 {
        let id = rng.random_range(1..=WORLD_ROWS);
        let got = point(db, id).await?;
        expect(matches(got, id), || format!("point {id} returned {got:?}"))?;
    }
    for _ in 0..20 {
        let ids: [i32; 20] = std::array::from_fn(|_| rng.random_range(1..=WORLD_ROWS));
        let rows = multi20(db, &ids).await?;
        expect(
            rows.len() == 20 && rows.iter().zip(ids).all(|(row, id)| matches(*row, id)),
            || format!("multi20 {ids:?} returned {rows:?}"),
        )?;
    }
    Ok(())
}

async fn verify_tenant_scope(db: &Db) -> DbResult<()> {
    let inside: Option<String> = db
        .transaction(Some("t07"), async |tx| Ok(query_one(tx, &CURRENT_TENANT, &[]).await?.try_get(0)?))
        .await?;
    expect(inside.as_deref() == Some("t07"), || format!("tenant inside transaction is {inside:?}"))?;
    for _ in 0..32 {
        let outside: Option<String> =
            query_one(&db.client().await?, &CURRENT_TENANT, &[]).await?.try_get(0)?;
        expect(outside.as_deref().unwrap_or("").is_empty(), || {
            format!("tenant leaked out of its transaction: {outside:?}")
        })?;
    }
    Ok(())
}

async fn verify_ledgers(db: &Db) -> DbResult<u64> {
    let client = db.client().await?;
    let mut entries = 0;
    for tenant in (0..TENANTS).map(tenant_name) {
        let mut seq = 0i64;
        let mut hash = ZERO_HASH.to_vec();
        for row in query(&client, &LEDGER_OF_TENANT, &[&tenant]).await? {
            let (row_seq, prev, entry, payload): (i64, Vec<u8>, Vec<u8>, Vec<u8>) =
                (row.try_get(0)?, row.try_get(1)?, row.try_get(2)?, row.try_get(3)?);
            expect(row_seq == seq + 1, || format!("{tenant}: seq {row_seq} follows {seq}"))?;
            expect(prev == hash, || format!("{tenant}: seq {row_seq} has the wrong prev_hash"))?;
            expect(entry == entry_hash(&prev, &tenant, &payload), || {
                format!("{tenant}: seq {row_seq} entry_hash does not recompute")
            })?;
            seq = row_seq;
            hash = entry;
            entries += 1;
        }
        let head = query_one(&client, &HEAD_OF_TENANT, &[&tenant]).await?;
        let (head_seq, head_hash): (i64, Vec<u8>) = (head.try_get(0)?, head.try_get(1)?);
        expect(head_seq == seq && head_hash == hash, || {
            format!("{tenant}: head is at seq {head_seq}, ledger ends at {seq}")
        })?;
    }
    Ok(entries)
}

async fn verify_encryption(db: &Db) -> DbResult<usize> {
    let rows = query(&db.client().await?, &PATIENT_SAMPLE, &[]).await?;
    expect(!rows.is_empty(), || "no patient rows to sample".to_string())?;
    for row in &rows {
        let (id, tenant, sealed): (Uuid, String, Vec<u8>) =
            (row.try_get(0)?, row.try_get(1)?, row.try_get(2)?);
        let ssn = db
            .cipher
            .open(&FieldCipher::associated_data(&tenant, "patient", "ssn", &id), &sealed)?;
        expect(ssn.len() == 11 && ssn[3] == b'-' && ssn[6] == b'-', || {
            format!("patient {id}: decrypted ssn is malformed")
        })?;
        let swapped = FieldCipher::associated_data(&tenant, "patient", "ssn", &Uuid::new_v4());
        expect(db.cipher.open(&swapped, &sealed).is_err(), || {
            format!("patient {id}: ssn decrypted under another row id")
        })?;
    }
    Ok(rows.len())
}

pub async fn check(db: &Db) -> DbResult<String> {
    verify_reads(db).await?;
    verify_tenant_scope(db).await?;
    let bursts = try_join_all((0..8u64).map(|task| async move {
        let mut rng = SmallRng::seed_from_u64(task);
        let mut cancelled = 0u32;
        for _ in 0..40 {
            let tenant = tenant_name(rng.random_range(0..TENANTS));
            regulated(db, &tenant, "check", &random_ssn(&mut rng)).await?;
            update(db, rng.random_range(1..=WORLD_ROWS), rng.random_range(1..=WORLD_ROWS)).await?;
            let deadline = Duration::from_micros(rng.random_range(0..CANCEL_WITHIN_MICROS));
            match timeout(deadline, regulated(db, &tenant, "cancelled", &random_ssn(&mut rng))).await {
                Ok(outcome) => outcome?,
                Err(_) => cancelled += 1,
            }
        }
        Ok::<_, DbError>(cancelled)
    }))
    .await?;
    verify_tenant_scope(db).await?;
    let entries = verify_ledgers(db).await?;
    let patients = verify_encryption(db).await?;
    Ok(format!(
        "reads verified; tenant scope verified; 640 regulated appends attempted, {} of them cancelled mid-flight; {entries} ledger entries verified; {patients} ssn values decrypted and rejected under a swapped row id",
        bursts.iter().sum::<u32>()
    ))
}
