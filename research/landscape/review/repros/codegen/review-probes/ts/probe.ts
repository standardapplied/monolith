import { readFileSync } from 'node:fs';
import { TaskReader } from './task_v1.ts';
import { OddReader } from './odd.ts';
import { KVReader } from './kv.ts';
const t = (n: string, f: () => unknown) => { try { console.log(n, '->', JSON.stringify(f(), (_k, v) => typeof v === 'bigint' ? v.toString() + 'n' : v)); } catch (e) { console.log(n, '-> THROWS', String(e)); } };
for (const f of ['v2.bin', 'v3.bin']) {
  const r = TaskReader.from(new Uint8Array(readFileSync(f)));
  t(`old v1 reader on ${f}`, () => ({ id: r.id(), title: r.title(), done: r.done(), assignee: r.assignee() }));
}
const o = OddReader.from(new Uint8Array(readFileSync('odd.bin')));
t('int4[] {1,NULL,3}', () => o.arr());
t('text[] {{a,b},{c,d}}', () => o.arr2());
t('numeric NaN', () => o.num());
t('time 24:00', () => o.tm());
t('timestamptz infinity', () => o.ts());
t('date infinity', () => o.d());
const kv = KVReader.from(new Uint8Array(24));
t('KV.v()', () => (kv as any).v());
t('truncated buffer', () => TaskReader.from(new Uint8Array(10)).title());
