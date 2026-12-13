from __future__ import annotations

import json
import math
import re
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import ui


def percentil(valores: list[int], p: int) -> int:
    if not valores:
        return 0
    ordenados = sorted(valores)
    return ordenados[max(1, math.ceil(len(ordenados) * p / 100)) - 1]


def venda_invalida(v: dict[str, Any], min_r: float, max_r: float) -> bool:
    usd, brl = v.get("valueUSD"), v.get("valueBRL")
    if isinstance(usd, bool) or isinstance(brl, bool):
        return True
    if not isinstance(usd, (int, float)) or not isinstance(brl, (int, float)):
        return True
    if not math.isfinite(usd) or not math.isfinite(brl) or usd <= 0 or brl <= 0:
        return True
    taxa = brl / usd
    return taxa < (min_r - 0.001) or taxa > (max_r + 0.001)


def contar_eventos(logs: list[dict[str, Any]]) -> tuple[dict[str, int], dict[str, int]]:
    sem_leitura = [e for e in logs if not str(e.get("cid", "")).startswith("p3-leitura-")]
    falhas = {
        "tempo": sum(1 for e in sem_leitura if e.get("svc") == "airlineshub" and e.get("event") == "falha.aplicada" and e.get("tipo") == "tempo"),
        "resposta": sum(1 for e in sem_leitura if e.get("svc") == "exchange" and e.get("event") == "falha.corrupcao"),
        "omissao": sum(1 for e in sem_leitura if e.get("svc") == "airlineshub" and e.get("event") == "falha.aplicada" and e.get("tipo") == "omissao"),
        "crash": sum(1 for e in sem_leitura if e.get("svc") == "fidelity" and e.get("event") == "falha.crash.inicio"),
    }
    ev = [str(e.get("event", "")) for e in logs if e.get("svc") == "imdtravel"]
    prefixos = {
        "flight_cache": "flight.degraded.cache",
        "flight_shed": "flight.shed_load",
        "exchange_invalid": "exchange.invalid_rate",
        "exchange_cache": "exchange.degraded.cache",
        "exchange_shed": "exchange.shed_load",
        "sell_unknown": "sell.outcome.unknown",
        "sell_shed": "sell.shed_load",
        "bonus_enqueued": "bonus.outbox.enqueued",
        "bonus_delivered": "bonus.outbox.delivered",
        "bonus_retry_later": "bonus.outbox.retry_later",
    }
    acoes = {k: sum(1 for s in ev if s.startswith(pref)) for k, pref in prefixos.items()}
    acoes["cb_open_blocks"] = sum(1 for s in ev if "CallNotPermittedException" in s)
    return falhas, acoes


def montar_metricas(
    versao: str, tag: str, commit: str, cfg: dict[str, Any], maquina: str, duracao_s: float,
    compras: list[dict[str, Any]], sales: list[dict[str, Any]], logs: list[dict[str, Any]],
    assentos: int, bonus: int, pontos: int,
) -> dict[str, Any]:
    tempos = [c["time_ms"] for c in compras]
    ok_201 = [c for c in compras if c["http_code"] == "201"]
    falhas, acoes = contar_eventos(logs)
    return {
        "versao": versao, "tag": tag, "commit": commit, "maquina": maquina,
        "executadoEm": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "duracaoTotalSeg": round(duracao_s, 1),
        "parametros": {
            "totalCompras": cfg["total_compras"], "concorrencia": cfg["concorrencia"],
            "intervaloOndaSec": cfg["intervalo_onda_sec"], "prazoMaxMs": cfg["prazo_ms"],
            "faults": cfg["faults"],
        },
        "metricas": {
            "comprasTentadas": len(compras),
            "comprasConcluidas201": len(ok_201),
            "compras201Normais": sum(1 for c in ok_201 if c["degraded"] is False),
            "compras201Degradadas": sum(1 for c in ok_201 if c["degraded"] is True),
            "respostasPorCodigo": dict(sorted(Counter(c["http_code"] for c in compras).items())),
            "degradacoes": dict(sorted(Counter(d for c in compras for d in c["degradations"]).items())),
            "tempoMs": {
                "media": round(sum(tempos) / len(tempos), 1) if tempos else 0.0,
                "min": min(tempos, default=0), "p50": percentil(tempos, 50),
                "p95": percentil(tempos, 95), "max": max(tempos, default=0),
            },
            "acimaDoPrazo": sum(1 for t in tempos if t > cfg["prazo_ms"]),
            "vendasRegistradas": len(sales),
            "vendasInvalidas": sum(1 for v in sales if venda_invalida(v, cfg["exchange_min"], cfg["exchange_max"])),
            "assentosConsumidos": assentos,
            "assentosSemVenda": assentos - len(sales),
            "bonusCreditados": bonus,
            "totalPontosFidelity": pontos,
        },
        "falhasObservadas": falhas,
        "acoesMecanismos": acoes,
    }


def _trilha(logs: list[dict[str, Any]], cid: str) -> list[str]:
    linhas = []
    for e in sorted((x for x in logs if x.get("cid") == cid), key=lambda x: str(x.get("ts", ""))):
        partes = [str(e.get("ts", ""))[11:23], str(e.get("svc", "-")), str(e.get("event", ""))]
        if e.get("ms") is not None:
            partes.append(f"ms={e['ms']}")
        for campo in ("path", "status", "statusOmitido", "tipo"):
            if e.get(campo) not in (None, ""):
                partes.append(str(e[campo]) if campo == "path" else f"{campo}={e[campo]}")
        if e.get("variante"):
            partes.append(f"variante={e['variante']} rateEnviado={e.get('rateEnviado')}")
        linhas.append("   " + "  ".join(partes))
    return linhas


def gerar_mecanismos_txt(versao: str, compras: list[dict[str, Any]], logs: list[dict[str, Any]], falhas: dict[str, int], acoes: dict[str, int]) -> str:
    por_cid = {c["cid"]: c for c in compras}
    out = [f"== Eventos registrados ({versao}) ==", "", "-- Falhas injetadas --", *(f"   {k}: {v}" for k, v in falhas.items())]

    def achar(pred) -> str | None:
        return next((str(e["cid"]) for e in logs if e.get("cid") and not str(e["cid"]).startswith("p3-leitura-") and pred(e)), None)

    def add(titulo: str, cid: str | None, nota: str = "") -> None:
        out.extend(["", f"== {titulo} =="])
        if not cid:
            out.append("   (nenhuma ocorrencia capturada nesta execucao)")
            return
        if nota:
            out.append(f"   {nota}")
        out.append(f"   cid: {cid}")
        if cid in por_cid:
            c = por_cid[cid]
            out.append(f"   resposta: HTTP {c['http_code']} ({c['time_ms']} ms) -> {c['body']}")
        out.extend(_trilha(logs, cid))

    if versao == "fault-tolerant":
        out += ["", "-- Acoes no IMDTravel --", *(f"   {k}: {v}" for k, v in acoes.items())]
        entregues = {e.get("cid") for e in logs if e.get("svc") == "imdtravel" and str(e.get("event", "")).startswith("bonus.outbox.delivered")}
        def achar_ou(padrao_pref: str, padrao_alt: str) -> str | None:
            return (
                achar(lambda e: e.get("svc") == "imdtravel" and bool(re.match(padrao_pref, str(e.get("event", "")))))
                or achar(lambda e: e.get("svc") == "imdtravel" and bool(re.match(padrao_alt, str(e.get("event", "")))))
            )

        add("1. GET /flight - Timeout + Cache local (Tempo)",
            achar(lambda e: e.get("svc") == "imdtravel" and bool(re.match(r"^flight\.degraded\.cache.*ResourceAccessException", str(e.get("event", ""))))))
        add("2. GET /flight - Circuit Breaker OPEN (cache rapido)",
            achar_ou(r"^flight\.degraded\.cache.*CallNotPermittedException", r"^flight\.shed_load.*CallNotPermittedException"))
        add("3. GET /convert - Validacao + Cache local (Resposta)",
            achar(lambda e: e.get("svc") == "imdtravel" and bool(re.match(r"^exchange\.degraded\.cache.*IllegalStateException", str(e.get("event", ""))))))
        add("4. GET /convert - Circuit Breaker OPEN (cache rapido)",
            achar_ou(r"^exchange\.degraded\.cache.*CallNotPermittedException", r"^exchange\.shed_load.*CallNotPermittedException"))
        add("5. POST /sell - Timeout + 0 retries + HTTP 200 (Omissao)",
            achar(lambda e: e.get("svc") == "imdtravel" and str(e.get("event", "")).startswith("sell.outcome.unknown")))
        add("6. POST /sell - Circuit Breaker OPEN (Load Shedding 503)",
            achar(lambda e: e.get("svc") == "imdtravel" and str(e.get("event", "")).startswith("sell.shed_load")))
        add("7. POST /bonus - BonusOutbox + Heartbeat + Entrega 1x (Crash)",
            achar(lambda e: e.get("svc") == "imdtravel" and str(e.get("event", "")).startswith("bonus.outbox.enqueued") and e.get("cid") in entregues))
        add("8. POST /bonus - Circuit Breaker OPEN (adiamento imediato)",
            achar(lambda e: e.get("svc") == "imdtravel" and bool(re.match(r"^fidelity\.degraded\.outbox.*CallNotPermittedException", str(e.get("event", ""))))))

        aberturas = [int(m.group(1)) for e in logs if e.get("svc") == "imdtravel" and "CallNotPermittedException" in str(e.get("event", "")) and (m := re.search(r"-(\d+)$", str(e.get("cid", ""))))]
        rec = next((c for c in compras if aberturas and c["seq"] > min(aberturas) and c["http_code"] == "201" and c["degraded"] is False), None)
        nota = f"primeiro CB OPEN na compra #{min(aberturas)}; recuperacao na compra #{rec['seq']}" if rec else ""
        add("9. Autorrecuperacao (P7) - 201 normal apos abertura de circuitos", rec["cid"] if rec else None, nota)
    else:
        ok_cids = {c["cid"] for c in compras if c["http_code"] == "201"}
        add("1. BASELINE sob Tempo (sem timeout)", achar(lambda e: e.get("svc") == "airlineshub" and e.get("event") == "falha.aplicada" and e.get("tipo") == "tempo"))
        add("2. BASELINE sob Resposta (taxa invalida aceita)", achar(lambda e: e.get("svc") == "exchange" and e.get("event") == "falha.corrupcao" and e.get("cid") in ok_cids))
        add("3. BASELINE sob Omissao (assento consumido + 500)", achar(lambda e: e.get("svc") == "airlineshub" and e.get("event") == "falha.aplicada" and e.get("tipo") == "omissao"))
        add("4. BASELINE sob Crash do Fidelity (assento consumido + 500)", achar(lambda e: e.get("svc") == "fidelity" and e.get("event") == "resposta.omitida"))
    return "\n".join(out) + "\n"


def gerar_resumo_txt(m: dict[str, Any]) -> str:
    met, p = m["metricas"], m["parametros"]
    fl = p["faults"]
    ok_201 = f"{met['comprasConcluidas201']} ({met['compras201Normais']} ok, {met['compras201Degradadas']} degrad.)" if m["versao"] == "fault-tolerant" else str(met["comprasConcluidas201"])
    linhas = [
        f"RESUMO: {m['versao']} (tag {m['tag']} @ {m['commit']}) | {m['executadoEm']} | {m['duracaoTotalSeg']}s",
        f"Maquina: {m['maquina']}",
        f"Carga:   {p['totalCompras']} compras, concorrencia={p['concorrencia']}, onda={p['intervaloOndaSec']}s",
        f"Falhas:  flight=({fl['flight']['p']},{fl['flight']['ttl']}s) convert=({fl['convert']['p']},{fl['convert']['ttl']}s) sell=({fl['sell']['p']},{fl['sell']['ttl']}s) bonus=({fl['bonus']['p']},{fl['bonus']['ttl']}s)",
        "",
        f"Compras tentadas:            {met['comprasTentadas']}",
        f"Compras concluidas (201):    {ok_201}",
        f"Respostas por codigo:        {ui.fmt_codes(met['respostasPorCodigo'])}",
        f"Tempo (ms):                  media={met['tempoMs']['media']} | p50={met['tempoMs']['p50']} | p95={met['tempoMs']['p95']} | max={met['tempoMs']['max']}",
        f"Compras > {p['prazoMaxMs']} ms:           {met['acimaDoPrazo']}",
        f"Vendas invalidas em /sales:  {met['vendasInvalidas']} (total /sales={met['vendasRegistradas']})",
        f"Assentos sem venda:          {met['assentosSemVenda']} (consumidos={met['assentosConsumidos']}, /sales={met['vendasRegistradas']})",
        f"Bonus Fidelity:              creditados={met['bonusCreditados']} | pontos={met['totalPontosFidelity']}",
    ]
    if met["degradacoes"]:
        linhas.append("Degradacoes:                 " + ", ".join(f"{k}={v}" for k, v in met["degradacoes"].items()))
    linhas.append("Falhas nas dependencias:     " + ", ".join(f"{k}={v}" for k, v in m["falhasObservadas"].items()))
    return "\n".join(linhas) + "\n"


def gerar_comparacao_md(out_dir: Path) -> Path | None:
    bp, fp = out_dir / "baseline" / "metricas.json", out_dir / "fault-tolerant" / "metricas.json"
    if not bp.exists() or not fp.exists():
        return None
    b, f = json.loads(bp.read_text(encoding="utf-8")), json.loads(fp.read_text(encoding="utf-8"))
    mb, mf, pf = b["metricas"], f["metricas"], f["parametros"]
    fl = pf["faults"]
    md = [
        "# Comparacao Parte 3: `BASELINE` vs `FAULT-TOLERANT`", "",
        f"- **BASELINE:** tag `{b['tag']}` (`{b['commit']}`), em `{b['executadoEm']}`",
        f"- **FAULT-TOLERANT:** tag `{f['tag']}` (`{f['commit']}`), em `{f['executadoEm']}`",
        f"- **Maquina:** {f['maquina']}",
        f"- **Carga:** {pf['totalCompras']} compras, concorrencia = {pf['concorrencia']} workers, cadencia = {pf['intervaloOndaSec']} s/onda, prazo = {pf['prazoMaxMs']} ms",
        f"- **Falhas simultaneas:** `flight` ({fl['flight']['p']}, {fl['flight']['ttl']}s), `convert` ({fl['convert']['p']}, {fl['convert']['ttl']}s), `sell` ({fl['sell']['p']}, {fl['sell']['ttl']}s), `bonus` ({fl['bonus']['p']}, {fl['bonus']['ttl']}s)",
        "", "## Comparacao", "",
        "| Medida | BASELINE | FAULT-TOLERANT |", "|---|---|---|",
        f"| Compras tentadas | {mb['comprasTentadas']} | {mf['comprasTentadas']} |",
        f"| Compras concluidas (201) | {mb['comprasConcluidas201']} | {mf['comprasConcluidas201']} ({mf['compras201Normais']} normais, {mf['compras201Degradadas']} degradadas) |",
        f"| Respostas por codigo | {ui.fmt_codes(mb['respostasPorCodigo'], markdown=True)} | {ui.fmt_codes(mf['respostasPorCodigo'], markdown=True)} |",
        f"| Tempo de resposta: medio / p95 / maximo | {mb['tempoMs']['media']} / {mb['tempoMs']['p95']} / {mb['tempoMs']['max']} ms | {mf['tempoMs']['media']} / {mf['tempoMs']['p95']} / {mf['tempoMs']['max']} ms |",
        f"| Compras que passaram do prazo (> {pf['prazoMaxMs']} ms) | {mb['acimaDoPrazo']} | {mf['acimaDoPrazo']} |",
        f"| Vendas com valor invalido em `/sales` | {mb['vendasInvalidas']} | {mf['vendasInvalidas']} |",
        f"| Assentos consumidos sem venda registrada | {mb['assentosSemVenda']} ({mb['assentosConsumidos']} vs {mb['vendasRegistradas']}) | {mf['assentosSemVenda']} ({mf['assentosConsumidos']} vs {mf['vendasRegistradas']}) |",
        f"| Bonus devidos x bonus creditados | {mb['assentosConsumidos']} (assentos) / {mb['vendasRegistradas']} (vendas) x {mb['bonusCreditados']} | {mf['vendasRegistradas']} (vendas) x {mf['bonusCreditados']} |",
        "", "## Falhas observadas nos logs", "",
        "| Falha | BASELINE | FAULT-TOLERANT |", "|---|---|---|",
        *(f"| {k} | {b['falhasObservadas'][k]} | {f['falhasObservadas'][k]} |" for k in ("tempo", "resposta", "omissao", "crash")),
        "", "## Acoes dos mecanismos (`FAULT-TOLERANT`)", "",
        *(f"- `{k}`: {v}" for k, v in f["acoesMecanismos"].items()),
        "", "## Degradacoes declaradas (`FAULT-TOLERANT`)", "",
        *([f"- `{k}`: {v}" for k, v in mf["degradacoes"].items()] or ["- (nenhuma)"]), "",
    ]
    destino = out_dir / "comparacao.md"
    destino.write_text("\n".join(md), encoding="utf-8")
    return destino
