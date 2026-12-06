mod db;
mod slice;

use std::process::ExitCode;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use hdrhistogram::Histogram;
use rand::rngs::SmallRng;
use rand::{Rng, SeedableRng};
use sha2::{Digest, Sha256};

use db::{Db, DbError, DbResult};
use slice::{tenant_name, TENANTS, WORLD_ROWS};

const SEED: u64 = 0x5eed_c0de;
const HISTOGRAM_SHARDS: usize = 16;
const HIGHEST_LATENCY_NANOS: u64 = 300_000_000_000;
const USAGE: &str = "usage: bench [--setup | --check | --ping] [--workload point|multi20|update|regulated] \
[--concurrency N] [--pool P] [--warmup-seconds S] [--seconds S] [--tx-pipeline] --conninfo \"...\"";

#[derive(Clone, Copy)]
enum Workload {
    Point,
    Multi20,
    Update,
    Regulated,
}

impl Workload {
    fn parse(name: &str) -> Result<Workload, String> {
        match name {
            "point" => Ok(Workload::Point),
            "multi20" => Ok(Workload::Multi20),
            "update" => Ok(Workload::Update),
            "regulated" => Ok(Workload::Regulated),
            other => Err(format!("unknown workload '{other}'")),
        }
    }

    fn name(self) -> &'static str {
        match self {
            Workload::Point => "point",
            Workload::Multi20 => "multi20",
            Workload::Update => "update",
            Workload::Regulated => "regulated",
        }
    }

    async fn request(self, db: &Db, rng: &mut SmallRng) -> DbResult<()> {
        let mut world_id = || rng.random_range(1..=WORLD_ROWS);
        match self {
            Workload::Point => slice::point(db, world_id()).await.map(drop),
            Workload::Multi20 => {
                let ids: [i32; 20] = std::array::from_fn(|_| world_id());
                slice::multi20(db, &ids).await.map(drop)
            }
            Workload::Update => slice::update(db, world_id(), world_id()).await,
            Workload::Regulated => {
                let tenant = tenant_name(rng.random_range(0..TENANTS));
                let ssn = slice::random_ssn(rng);
                slice::regulated(db, &tenant, "Jane Doe", &ssn).await
            }
        }
    }
}

enum Mode {
    Bench,
    Setup,
    Check,
    Ping,
}

struct Args {
    mode: Mode,
    workload: Workload,
    concurrency: u64,
    pool: usize,
    warmup: Duration,
    seconds: u64,
    conninfo: String,
    pipeline_tx: bool,
}

fn parse_args(mut raw: impl Iterator<Item = String>) -> Result<Args, String> {
    let mut args = Args {
        mode: Mode::Bench,
        workload: Workload::Point,
        concurrency: 64,
        pool: 16,
        warmup: Duration::from_secs(10),
        seconds: 30,
        conninfo: String::new(),
        pipeline_tx: false,
    };
    while let Some(flag) = raw.next() {
        let mut value = || raw.next().ok_or_else(|| format!("{flag} needs a value"));
        let number = |text: String| text.parse::<u64>().map_err(|_| format!("'{text}' is not a number"));
        match flag.as_str() {
            "--setup" => args.mode = Mode::Setup,
            "--check" => args.mode = Mode::Check,
            "--ping" => args.mode = Mode::Ping,
            "--tx-pipeline" => args.pipeline_tx = true,
            "--workload" => args.workload = Workload::parse(&value()?)?,
            "--concurrency" => args.concurrency = number(value()?)?,
            "--pool" => args.pool = number(value()?)? as usize,
            "--warmup-seconds" => args.warmup = Duration::from_secs(number(value()?)?),
            "--seconds" => args.seconds = number(value()?)?,
            "--conninfo" => args.conninfo = value()?,
            other => return Err(format!("unknown flag '{other}'")),
        }
    }
    if args.conninfo.is_empty() {
        return Err("--conninfo is required".into());
    }
    if args.concurrency == 0 || args.pool == 0 || args.seconds == 0 {
        return Err("--concurrency, --pool and --seconds must be at least 1".into());
    }
    Ok(args)
}

fn field_key() -> [u8; 32] {
    let secret = std::env::var("SPIKE_FIELD_KEY").unwrap_or_else(|_| "spike-only-field-key".into());
    Sha256::digest(secret.as_bytes()).into()
}

fn process_usage() -> (f64, f64) {
    // SAFETY: getrusage only writes into the zero-initialised struct we pass it.
    let usage = unsafe {
        let mut usage: libc::rusage = std::mem::zeroed();
        libc::getrusage(libc::RUSAGE_SELF, &mut usage);
        usage
    };
    let seconds = |time: libc::timeval| time.tv_sec as f64 + time.tv_usec as f64 / 1e6;
    (usage.ru_maxrss as f64 / 1024.0, seconds(usage.ru_utime) + seconds(usage.ru_stime))
}

fn new_histogram() -> Histogram<u64> {
    Histogram::new_with_bounds(1, HIGHEST_LATENCY_NANOS, 3).expect("static histogram bounds are valid")
}

async fn bench(db: Arc<Db>, args: &Args) -> DbResult<String> {
    if matches!(args.workload, Workload::Point | Workload::Multi20) {
        slice::verify_reads(&db).await?;
    }
    let shards: Arc<Vec<Mutex<Histogram<u64>>>> =
        Arc::new((0..HISTOGRAM_SHARDS).map(|_| Mutex::new(new_histogram())).collect());
    let errors = Arc::new(AtomicU64::new(0));
    let workload = args.workload;
    let measure_from = Instant::now() + args.warmup;
    let stop_at = measure_from + Duration::from_secs(args.seconds);

    let tasks: Vec<_> = (0..args.concurrency)
        .map(|task| {
            let (db, shards, errors) = (db.clone(), shards.clone(), errors.clone());
            tokio::spawn(async move {
                let mut rng = SmallRng::seed_from_u64(SEED + task);
                let shard = &shards[task as usize % HISTOGRAM_SHARDS];
                loop {
                    let started = Instant::now();
                    if started >= stop_at {
                        break;
                    }
                    let outcome = workload.request(&db, &mut rng).await;
                    if let Err(error) = &outcome
                        && errors.fetch_add(1, Ordering::Relaxed) == 0
                    {
                        eprintln!("first error: {error}");
                    }
                    if started >= measure_from && outcome.is_ok() {
                        let nanos = started.elapsed().as_nanos() as u64;
                        shard.lock().expect("histogram lock").saturating_record(nanos);
                    }
                }
            })
        })
        .collect();
    for task in tasks {
        task.await.map_err(|e| DbError::Integrity(format!("bench task failed: {e}")))?;
    }
    let measured = measure_from.elapsed().as_secs_f64();

    let mut latencies = new_histogram();
    for shard in shards.iter() {
        latencies
            .add(&*shard.lock().expect("histogram lock"))
            .expect("shards share the same bounds");
    }
    let micros = |quantile: f64| latencies.value_at_quantile(quantile) as f64 / 1000.0;
    let (rss_mb, cpu_seconds) = process_usage();
    Ok(format!(
        "{{\"arm\":\"rust\",\"workload\":\"{}\",\"concurrency\":{},\"pool\":{},\"seconds\":{},\"requests\":{},\"errors\":{},\"rps\":{:.1},\"p50_us\":{:.1},\"p90_us\":{:.1},\"p99_us\":{:.1},\"p999_us\":{:.1},\"max_us\":{:.1},\"rss_mb\":{:.1},\"cpu_seconds\":{:.2},\"tx_pipeline\":{}}}",
        workload.name(),
        args.concurrency,
        args.pool,
        args.seconds,
        latencies.len(),
        errors.load(Ordering::Relaxed),
        latencies.len() as f64 / measured,
        micros(0.5),
        micros(0.9),
        micros(0.99),
        micros(0.999),
        latencies.max() as f64 / 1000.0,
        rss_mb,
        cpu_seconds,
        db.pipeline_tx,
    ))
}

async fn run(args: &Args) -> DbResult<String> {
    let db = Arc::new(Db::connect(&args.conninfo, args.pool, field_key(), args.pipeline_tx)?);
    match args.mode {
        Mode::Setup => slice::setup(&db).await.map(|_| "schema created and filled".to_string()),
        Mode::Check => slice::check(&db).await.map(|summary| format!("check passed: {summary}")),
        Mode::Ping => slice::point(&db, 1).await.map(|row| format!("ping ok: {row:?}")),
        Mode::Bench => bench(db, args).await,
    }
}

#[tokio::main]
async fn main() -> ExitCode {
    if std::env::args().nth(1).as_deref() == Some("--version") {
        println!("bench {}", env!("CARGO_PKG_VERSION"));
        return ExitCode::SUCCESS;
    }
    let args = match parse_args(std::env::args().skip(1)) {
        Ok(args) => args,
        Err(message) => {
            eprintln!("{message}\n{USAGE}");
            return ExitCode::from(2);
        }
    };
    match run(&args).await {
        Ok(line) => {
            println!("{line}");
            ExitCode::SUCCESS
        }
        Err(error) => {
            eprintln!("failed: {error}");
            ExitCode::FAILURE
        }
    }
}
