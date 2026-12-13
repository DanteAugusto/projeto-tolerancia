#!/usr/bin/env python3
"""Experimento comparativo da Parte 3: BASELINE vs FAULT-TOLERANT com todas as 4 falhas ligadas."""
from __future__ import annotations

import sys

sys.dont_write_bytecode = True

import argparse
import csv
import json
import os
import platform
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import analise
import ui

DEFAULTS: dict[str, Any] = {
    "total_compras": 120, "concorrencia": 4, "intervalo_onda_sec": 1.8,
    "prazo_ms": 5000, "drain_wait_sec": 90, "host_port": 8080,
    "catalog_seats": 20, "exchange_min": 5.00, "exchange_max": 6.00,
    "faults": {
        "flight": {"p": 0.20, "ttl": 5},
        "convert": {"p": 0.25, "ttl": 3},
        "sell": {"p": 0.15, "ttl": 6},
        "bonus": {"p": 0.20, "ttl": 5},
    },
}
TAGS = {"baseline": "BASELINE", "fault-tolerant": "FAULT-TOLERANT"}


def run(cmd: list[str], cwd: Path, env: dict[str, str] | None = None, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, cwd=cwd, env=env, text=True, capture_output=True, check=check)


def info_maquina(repo: Path) -> str:
    docker_v = run(["docker", "--version"], repo, check=False).stdout.strip() or "indisponivel"
    ram = "?"
    if Path("/proc/meminfo").exists():
        for line in Path("/proc/meminfo").read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.startswith("MemTotal:"):
                ram = f"{int(line.split()[1]) / 1048576:.1f} GB"
                break
    return f"{platform.system()} {platform.release()} ({platform.machine()}) | {os.cpu_count()} cores, RAM {ram} | {docker_v}"


def montar_pares(total: int) -> list[tuple[str, str]]:
    dias = ["2026-12-01", "2026-12-02", "2026-12-03"]
    if total > 150:
        dias += ["2026-12-04", "2026-12-05", "2026-12-06", "2026-12-07"]
    return [(voo, dia) for dia in dias for voo in ("IMD100", "IMD200", "IMD300")]


def compose_env(cfg: dict[str, Any]) -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if not k.startswith("FAULT_")}
    f = cfg["faults"]
    env.update({
        "IMAGE_TAG": "parte2", "IMDTRAVEL_HOST_PORT": str(cfg["host_port"]),
        "CATALOG_SEATS": str(cfg["catalog_seats"]),
        "EXCHANGE_MIN": f"{cfg['exchange_min']:.2f}", "EXCHANGE_MAX": f"{cfg['exchange_max']:.2f}",
        "FAULT_FLIGHT_P": str(f["flight"]["p"]), "FAULT_FLIGHT_TTL_SEC": str(f["flight"]["ttl"]),
        "FAULT_CONVERT_P": str(f["convert"]["p"]), "FAULT_CONVERT_TTL_SEC": str(f["convert"]["ttl"]),
        "FAULT_SELL_P": str(f["sell"]["p"]), "FAULT_SELL_TTL_SEC": str(f["sell"]["ttl"]),
        "FAULT_BONUS_P": str(f["bonus"]["p"]), "FAULT_BONUS_TTL_SEC": str(f["bonus"]["ttl"]),
    })
    return env


def fazer_compra(url: str, seq: int, cid: str, voo: str, dia: str, usuario: str) -> dict[str, Any]:
    req = urllib.request.Request(
        f"{url}/buyTicket",
        data=json.dumps({"flight": voo, "day": dia, "user": usuario}).encode(),
        headers={"Content-Type": "application/json", "X-Correlation-Id": cid},
        method="POST",
    )
    t0, code, body = time.perf_counter(), "000", ""
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            code, body = str(resp.status), resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        code, body = str(err.code), err.read().decode("utf-8", errors="replace")
    except Exception as err:
        body = f"{type(err).__name__}: {err}"
    ms = int(round((time.perf_counter() - t0) * 1000))

    degraded, degradations = None, []
    try:
        parsed = json.loads(body)
        if isinstance(parsed, dict):
            degraded = bool(parsed["degraded"]) if "degraded" in parsed else None
            if isinstance(parsed.get("degradations"), list):
                degradations = [str(x) for x in parsed["degradations"]]
    except ValueError:
        pass
    return {"seq": seq, "cid": cid, "flight": voo, "day": dia, "http_code": code, "time_ms": ms, "degraded": degraded, "degradations": degradations, "body": " ".join(body.split())}


def disparar_carga(versao: str, usuario: str, exec_id: int, pares: list[tuple[str, str]], cfg: dict[str, Any]) -> tuple[list[dict[str, Any]], float]:
    url = f"http://localhost:{cfg['host_port']}"
    total, conc, onda_sec, prazo = cfg["total_compras"], cfg["concorrencia"], cfg["intervalo_onda_sec"], cfg["prazo_ms"]
    resultados: list[dict[str, Any]] = []
    counts: dict[str, int] = {}
    lock, stats = threading.Lock(), {"acima": 0, "max": 0}
    t0 = time.perf_counter()

    def worker(w: int) -> None:
        for passo_idx, seq in enumerate(range(w + 1, total + 1, conc)):
            alvo = t0 + passo_idx * onda_sec
            espera = alvo - time.perf_counter()
            if espera > 0:
                time.sleep(espera)
            voo, dia = pares[(seq - 1) % len(pares)]
            res = fazer_compra(url, seq, f"p3-{versao}-{exec_id}-{seq}", voo, dia, usuario)
            with lock:
                resultados.append(res)
                counts[res["http_code"]] = counts.get(res["http_code"], 0) + 1
                stats["acima"] += int(res["time_ms"] > prazo)
                stats["max"] = max(stats["max"], res["time_ms"])
                ui.progresso(len(resultados), total, counts, stats["acima"], stats["max"])

    with ThreadPoolExecutor(max_workers=conc) as pool:
        for fut in [pool.submit(worker, w) for w in range(conc)]:
            fut.result()
    resultados.sort(key=lambda r: r["seq"])
    return resultados, time.perf_counter() - t0


def aguardar_fidelity(workdir: Path, usuario: str, vendas: int, max_wait: int) -> tuple[int, int, int]:
    prev, cur, pontos, stable = -1, 0, 0, 0
    for elapsed in range(max_wait):
        ok = run(["docker", "compose", "exec", "-T", "imdtravel", "curl", "-sf", "--max-time", "2", "http://fidelity:8080/health"], workdir, check=False).returncode == 0
        if ok:
            pts = run(["docker", "compose", "exec", "-T", "imdtravel", "curl", "-s", "--max-time", "5", f"http://fidelity:8080/points?user={usuario}"], workdir, check=False)
            try:
                data = json.loads(pts.stdout)
                cur, pontos = len(data.get("entries", [])), int(data.get("totalPoints", 0))
            except (ValueError, TypeError):
                time.sleep(1)
                continue
            if (vendas > 0 and cur >= vendas) or (stable + 1 >= 10 and cur == prev):
                return cur, pontos, elapsed + 1
            stable, prev = (stable + 1 if cur == prev else 0), cur
        else:
            stable = 0
        time.sleep(1)
    return cur, pontos, max_wait


def coletar_estado_final(workdir: Path, versao: str, inicio_iso: str, pares: list[tuple[str, str]], seats_por_par: int) -> tuple[list[dict[str, Any]], int]:
    raw = run(["docker", "compose", "logs", "--no-log-prefix", "--since", inicio_iso], workdir, check=False).stdout
    logs = []
    for linha in raw.splitlines():
        try:
            obj = json.loads(linha)
            if isinstance(obj, dict):
                logs.append(obj)
        except ValueError:
            pass

    consumidos, falhas_leitura = 0, 0
    for idx, (voo, dia) in enumerate(pares, 1):
        lido = False
        for _ in range(3):
            r = run(["docker", "compose", "exec", "-T", "airlineshub", "curl", "-s", "--max-time", "30",
                     "-H", f"X-Correlation-Id: p3-leitura-{versao}-{idx}", f"http://localhost:8080/flight?flight={voo}&day={dia}"], workdir, check=False)
            try:
                consumidos += seats_por_par - int(json.loads(r.stdout)["seatsAvailable"])
                lido = True
                break
            except (ValueError, KeyError, TypeError):
                time.sleep(1)
        if not lido:
            falhas_leitura += 1
    if falhas_leitura:
        print(ui.c("yellow", f" (aviso: {falhas_leitura} par(es) sem leitura de estoque)"), end="")
    return logs, consumidos


def salvar_artefatos(out_dir: Path, compras: list[dict[str, Any]], sales: list[dict[str, Any]], logs: list[dict[str, Any]], metricas: dict[str, Any]) -> None:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True)
    with (out_dir / "compras.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["seq", "cid", "flight", "day", "http_code", "time_ms", "degraded", "degradations"])
        for c in compras:
            w.writerow([c["seq"], c["cid"], c["flight"], c["day"], c["http_code"], c["time_ms"],
                        "" if c["degraded"] is None else str(c["degraded"]).lower(), ";".join(c["degradations"])])
    (out_dir / "sales.json").write_text(json.dumps(sales, indent=2) + "\n", encoding="utf-8")
    (out_dir / "logs.jsonl").write_text("\n".join(json.dumps(e, ensure_ascii=False) for e in logs) + ("\n" if logs else ""), encoding="utf-8")
    (out_dir / "metricas.json").write_text(json.dumps(metricas, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    (out_dir / "resumo.txt").write_text(analise.gerar_resumo_txt(metricas), encoding="utf-8")
    (out_dir / "mecanismos-em-acao.txt").write_text(
        analise.gerar_mecanismos_txt(metricas["versao"], compras, logs, metricas["falhasObservadas"], metricas["acoesMecanismos"]), encoding="utf-8",
    )


def garantir_tags(repo: Path, tags: tuple[str, ...]) -> None:
    if any(run(["git", "rev-parse", "--verify", t], repo, check=False).returncode != 0 for t in tags):
        run(["git", "fetch", "origin", "--tags"], repo)


def executar_versao(repo: Path, out_root: Path, versao: str, idx: int, total_fases: int, cfg: dict[str, Any], maquina: str) -> dict[str, Any]:
    tag = TAGS[versao]
    garantir_tags(repo, (tag, "FAULT-TOLERANT"))
    commit = run(["git", "rev-parse", "--short", f"{tag}^{{commit}}"], repo).stdout.strip()
    ui.fase(idx, total_fases, versao.upper(), f"tag {tag} @ {commit}")

    workdir = repo.parent / f"imdtravel-p3-{versao}"
    run(["docker", "compose", "down", "-v", "--remove-orphans"], repo, check=False)
    if workdir.exists():
        run(["docker", "compose", "down", "-v", "--remove-orphans"], workdir, check=False)
        run(["git", "worktree", "remove", "--force", str(workdir)], repo, check=False)
        shutil.rmtree(workdir, ignore_errors=True)
    run(["git", "worktree", "prune"], repo, check=False)
    try:
        run(["git", "worktree", "add", "--detach", str(workdir), tag], repo)
        (workdir / "docker-compose.yml").write_text(run(["git", "show", "FAULT-TOLERANT:docker-compose.yml"], repo).stdout, encoding="utf-8")

        ui.passo("Subindo containers limpos com as 4 falhas ligadas... ", fim="")
        t0 = time.perf_counter()
        up = run(["docker", "compose", "up", "-d", "--build", "--wait"], workdir, env=compose_env(cfg), check=False)
        if up.returncode != 0:
            print(ui.c("red", "falhou!"))
            raise RuntimeError(up.stderr or up.stdout)
        print(ui.c("green", f"pronto ({time.perf_counter() - t0:.0f}s)"))

        exec_id, inicio_iso = int(time.time()), datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        usuario = f"p3-{versao}-{exec_id}"
        time.sleep(1)

        pares = montar_pares(cfg["total_compras"])
        compras, duracao_s = disparar_carga(versao, usuario, exec_id, pares, cfg)

        try:
            with urllib.request.urlopen(f"http://localhost:{cfg['host_port']}/sales", timeout=15) as r:
                sales = json.loads(r.read().decode("utf-8"))
        except Exception:
            sales = []

        ui.passo("Aguardando Fidelity estabilizar / drenar bonus... ", fim="")
        bonus, pontos, espera = aguardar_fidelity(workdir, usuario, len(sales), cfg["drain_wait_sec"])
        print(ui.c("green", f"{bonus} bonus creditados ({espera}s)"))

        ui.passo("Coletando logs estruturados e estoque no AirlinesHub... ", fim="")
        logs, assentos = coletar_estado_final(workdir, versao, inicio_iso, pares, cfg["catalog_seats"])
        print(ui.c("green", "pronto"))

        metricas = analise.montar_metricas(versao, tag, commit, cfg, maquina, duracao_s, compras, sales, logs, assentos, bonus, pontos)
        salvar_artefatos(out_root / versao, compras, sales, logs, metricas)
        return metricas
    finally:
        if workdir.exists():
            run(["docker", "compose", "down", "-v", "--remove-orphans"], workdir, check=False)
            run(["git", "worktree", "remove", "--force", str(workdir)], repo, check=False)
            shutil.rmtree(workdir, ignore_errors=True)


def main() -> int:
    p = argparse.ArgumentParser(description="Executa e compara BASELINE vs FAULT-TOLERANT com as 4 falhas ligadas.")
    p.add_argument("alvo", nargs="?", default="ambos", choices=["baseline", "fault-tolerant", "ambos"])
    p.add_argument("--compras", type=int, default=DEFAULTS["total_compras"], help="Total de compras (padrao: 120)")
    p.add_argument("--concorrencia", type=int, default=DEFAULTS["concorrencia"], help="Workers simultaneos (padrao: 4)")
    p.add_argument("--intervalo", type=float, default=DEFAULTS["intervalo_onda_sec"], help="Cadencia entre ondas em s (padrao: 1.8)")
    p.add_argument("--out-dir", type=Path, default=None, help="Pasta de saida (padrao: evidencias/)")
    args = p.parse_args()

    if args.compras < 1 or args.concorrencia < 1 or args.intervalo < 0:
        print(ui.c("red", "Parametros invalidos: --compras >= 1, --concorrencia >= 1, --intervalo >= 0."), file=sys.stderr)
        return 2

    top = run(["git", "rev-parse", "--show-toplevel"], Path(__file__).resolve().parent, check=False)
    if top.returncode != 0 or not top.stdout.strip():
        print(ui.c("red", "Execute este script dentro do repositorio git projeto-tolerancia."), file=sys.stderr)
        return 2
    repo = Path(top.stdout.strip())
    if run(["docker", "info"], repo, check=False).returncode != 0:
        print(ui.c("red", "Docker nao esta acessivel. Inicie o Docker Desktop/daemon e tente novamente."), file=sys.stderr)
        return 2

    cfg = {**DEFAULTS, "total_compras": args.compras, "concorrencia": args.concorrencia, "intervalo_onda_sec": args.intervalo}
    out_root = args.out_dir or (repo / "evidencias")
    ui.banner(cfg)
    maquina = info_maquina(repo)

    alvos = ["baseline", "fault-tolerant"] if args.alvo == "ambos" else [args.alvo]
    for i, versao in enumerate(alvos, 1):
        executar_versao(repo, out_root, versao, i, len(alvos), cfg, maquina)

    comp = analise.gerar_comparacao_md(out_root)
    if comp:
        b = json.loads((out_root / "baseline" / "metricas.json").read_text(encoding="utf-8"))
        f = json.loads((out_root / "fault-tolerant" / "metricas.json").read_text(encoding="utf-8"))
        ui.tabela_comparativa(b, f)
        print(f"\n{ui.c('green', '✓')} Evidencias salvas em {ui.c('bold', str(out_root))} (tabela em {ui.c('bold', comp.name)})")
    else:
        print(f"\n{ui.c('green', '✓')} Evidencias salvas em {ui.c('bold', str(out_root / alvos[0]))}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
