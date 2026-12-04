// 공공데이터 원본 파일을 압축해 Firebase Hosting으로 배포할 public/data 폴더를 만든다.
//
// 사용법:
//   node scripts/build-data.mjs --timetable <시간표.csv> --stations <역사마스터.csv> --bus <버스노선.xlsx>
//                               [--transfers <환승.csv>] [--depths <심도.csv>] [--version 2026-11-30]
//
// 앱은 data/manifest.json을 받아 해시가 바뀐 파일만 내려받는다. 파일은 해시가 들어간 경로에 두어
// 내용이 바뀌면 주소도 바뀌므로, CDN에 오래 캐시해도 예전 파일이 내려가지 않는다.
import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { basename, dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { gzipSync } from "node:zlib";

// 앱의 RailFile과 같은 이름·저장 파일명이어야 한다.
const TYPES = {
  timetable: { type: "TIMETABLE", filename: "timetable.csv" },
  stations: { type: "STATIONS", filename: "stations.csv" },
  transfers: { type: "TRANSFERS", filename: "transfers.csv" },
  depths: { type: "DEPTHS", filename: "depths.csv" },
  bus: { type: "BUS", filename: "bus_routes" },
};

function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i += 2) {
    const key = argv[i];
    const value = argv[i + 1];
    if (!key?.startsWith("--") || value === undefined) {
      throw new Error(`잘못된 인자: ${key ?? ""}`);
    }
    args[key.slice(2)] = value;
  }
  return args;
}

function today() {
  const kst = new Date(Date.now() + 9 * 3_600_000);
  return kst.toISOString().slice(0, 10);
}

const args = parseArgs(process.argv.slice(2));
const unknown = Object.keys(args).filter((key) => key !== "version" && !(key in TYPES));
if (unknown.length) throw new Error(`알 수 없는 인자: ${unknown.join(", ")}`);
if (!args.timetable) throw new Error("--timetable은 꼭 필요합니다.");

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const output = join(root, "public", "data");
rmSync(output, { recursive: true, force: true });
mkdirSync(output, { recursive: true });

const files = [];
for (const [key, { type, filename }] of Object.entries(TYPES)) {
  if (!args[key]) continue;
  const raw = readFileSync(args[key]);
  const sha256 = createHash("sha256").update(raw).digest("hex");
  const packed = gzipSync(raw, { level: 9 });
  const path = `${sha256.slice(0, 16)}/${filename}.gz`;
  mkdirSync(join(output, dirname(path)), { recursive: true });
  writeFileSync(join(output, path), packed);
  files.push({ type, path, sha256, bytes: packed.length, rawBytes: raw.length, source: basename(args[key]) });
  console.log(`${type.padEnd(9)} ${(raw.length / 1e6).toFixed(1)}MB → ${(packed.length / 1e6).toFixed(1)}MB  ${path}`);
}

const manifest = { version: args.version ?? today(), files };
writeFileSync(join(output, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
const total = files.reduce((sum, file) => sum + file.bytes, 0);
console.log(`manifest.json 버전 ${manifest.version} · 처음 설치 시 내려받는 양 ${(total / 1e6).toFixed(1)}MB`);
