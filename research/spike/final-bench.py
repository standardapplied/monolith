import json, subprocess, sys, time, glob
C = "host=localhost port=5432 dbname=spike user=postgres"
WCP = "java-wire/wire/target/wire-0.jar:java-wire/baseline/target/baseline-0.jar:" + ":".join(sorted(glob.glob("java-wire/baseline/target/lib/*.jar")))
V = {
 "ffm-jvm":     (["java","--enable-native-access=ALL-UNNAMED","-cp","ffm-async/target/classes","spike.Bench"], ["--sequential-tx"]),
 "wire-jvm":    (["java","-cp",WCP,"spike.bench.Bench","--arm","java-wire"], []),
 "jdbc-jvm":    (["java","-cp",WCP,"spike.bench.Bench","--arm","jdbc"], []),
 "rust":        (["rust/target/x86_64-unknown-linux-gnu/release/bench"], ["--tx-pipeline"]),
 "wire-native": (["java-wire/native/bench-native","--arm","java-wire"], []),
 "ffm-native":  (["ffm-async/target/bench-native"], ["--sequential-tx"]),
}
FULL = [("point",16),("point",64),("point",256),("multi20",16),("multi20",64),("update",64),("regulated",64)]
NATIVE = [("point",64),("multi20",64),("regulated",64)]
out = open("final-results.jsonl","a")
def run(cmd):
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    return p
for rnd in range(1, int(sys.argv[1])+1):
    for wl, conc in FULL:
        for name,(base,extra) in V.items():
            if name.endswith("native") and (wl,conc) not in NATIVE: continue
            if wl == "regulated":
                run(base+["--setup","--conninfo",C])
            p = run(base+["--workload",wl,"--concurrency",str(conc),"--pool","16","--warmup-seconds","5","--seconds","20","--conninfo",C]+extra)
            line = [l for l in p.stdout.splitlines() if l.startswith("{")]
            rec = json.loads(line[-1]) if line else {"error": (p.stderr or p.stdout)[-300:]}
            rec.update(variant=name, round=rnd, wl=wl, conc=conc)
            if wl == "regulated":
                rec["check_exit"] = run(base+["--check","--conninfo",C]).returncode
            out.write(json.dumps(rec)+"\n"); out.flush()
            time.sleep(1)
print("done")
