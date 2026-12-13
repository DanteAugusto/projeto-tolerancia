from __future__ import annotations

import sys
from typing import Any

IS_TTY = sys.stdout.isatty()
_ANSI = {"bold": "1", "dim": "2", "red": "31", "green": "32", "yellow": "33", "cyan": "36"}


def c(cor: str, texto: str) -> str:
    return f"\033[{_ANSI[cor]}m{texto}\033[0m" if IS_TTY else texto


def banner(cfg: dict[str, Any]) -> None:
    f = cfg["faults"]
    print(c("cyan", "━" * 78))
    print(c("bold", "  IMDTravel · Experimento Parte 3 (BASELINE vs FAULT-TOLERANT)"))
    print(f"  Carga: {cfg['total_compras']} compras | {cfg['concorrencia']} workers | pausa {cfg['intervalo_sec']}s | prazo P1 = {cfg['prazo_ms']} ms")
    print(
        f"  Falhas simultaneas: Tempo({f['flight']['p']},{f['flight']['ttl']}s)  "
        f"Resposta({f['convert']['p']},{f['convert']['ttl']}s)  "
        f"Omissao({f['sell']['p']},{f['sell']['ttl']}s)  "
        f"Crash({f['bonus']['p']},{f['bonus']['ttl']}s)"
    )
    print(c("cyan", "━" * 78))


def fase(indice: int, total: int, titulo: str, detalhe: str) -> None:
    print(f"\n{c('cyan', '▶')} {c('bold', f'[{indice}/{total}] {titulo}')} {c('dim', f'({detalhe})')}")


def passo(texto: str, fim: str = "\n") -> None:
    print(f"  • {texto}", end=fim, flush=True)


def progresso(done: int, total: int, counts: dict[str, int], acima_prazo: int, max_ms: int) -> None:
    cheios = int(20 * done / max(total, 1))
    barra = "█" * cheios + "░" * (20 - cheios)
    codigos = " ".join(f"{k}:{v}" for k, v in sorted(counts.items()))
    prazo = c("red", str(acima_prazo)) if acima_prazo else c("green", "0")
    linha = f"  • [{barra}] {done:3d}/{total} ({int(100 * done / max(total, 1)):3d}%) | {codigos} | >5s:{prazo} | max:{max_ms}ms"
    if IS_TTY:
        print(f"\r{linha}\033[K", end="\n" if done == total else "", flush=True)
    elif done == total or done % 20 == 0:
        print(linha, flush=True)


def fmt_codes(codigos: dict[str, int], markdown: bool = False) -> str:
    itens = []
    for k, v in sorted(codigos.items()):
        nome = "sem resposta" if k == "000" else k
        itens.append(f"`{nome}`: {v}" if markdown else f"{nome}:{v}")
    return ", ".join(itens) or "-"


def tabela_comparativa(base: dict[str, Any], ft: dict[str, Any]) -> None:
    mb, mf = base["metricas"], ft["metricas"]
    prazo = ft["parametros"]["prazoMaxMs"]
    linhas = [
        ("Compras tentadas", str(mb["comprasTentadas"]), str(mf["comprasTentadas"])),
        ("Compras concluidas (201)", str(mb["comprasConcluidas201"]),
         f"{mf['comprasConcluidas201']} ({mf['compras201Normais']} ok, {mf['compras201Degradadas']} degrad.)"),
        ("Respostas por codigo", fmt_codes(mb["respostasPorCodigo"]), fmt_codes(mf["respostasPorCodigo"])),
        ("Tempo: medio / p95 / max",
         f"{mb['tempoMs']['media']} / {mb['tempoMs']['p95']} / {mb['tempoMs']['max']} ms",
         f"{mf['tempoMs']['media']} / {mf['tempoMs']['p95']} / {mf['tempoMs']['max']} ms"),
        (f"Compras > {prazo} ms", str(mb["acimaDoPrazo"]), str(mf["acimaDoPrazo"])),
        ("Vendas invalidas em /sales", str(mb["vendasInvalidas"]), str(mf["vendasInvalidas"])),
        ("Assentos sem venda",
         f"{mb['assentosSemVenda']} ({mb['assentosConsumidos']} vs {mb['vendasRegistradas']})",
         f"{mf['assentosSemVenda']} ({mf['assentosConsumidos']} vs {mf['vendasRegistradas']})"),
        ("Bonus devidos x creditados",
         f"{mb['assentosConsumidos']} x {mb['bonusCreditados']}",
         f"{mf['vendasRegistradas']} x {mf['bonusCreditados']}"),
    ]
    w0 = max(len("Medida (Secao 3.3)"), *(len(r[0]) for r in linhas))
    w1 = max(len("BASELINE"), *(len(r[1]) for r in linhas))
    w2 = max(len("FAULT-TOLERANT"), *(len(r[2]) for r in linhas))
    print(f"\n┌{'─' * (w0 + 2)}┬{'─' * (w1 + 2)}┬{'─' * (w2 + 2)}┐")
    print(f"│ {c('bold', 'Medida (Secao 3.3)'.ljust(w0))} │ {c('yellow', 'BASELINE'.ljust(w1))} │ {c('green', 'FAULT-TOLERANT'.ljust(w2))} │")
    print(f"├{'─' * (w0 + 2)}┼{'─' * (w1 + 2)}┼{'─' * (w2 + 2)}┤")
    for nome, vb, vf in linhas:
        print(f"│ {nome.ljust(w0)} │ {vb.ljust(w1)} │ {vf.ljust(w2)} │")
    print(f"└{'─' * (w0 + 2)}┴{'─' * (w1 + 2)}┴{'─' * (w2 + 2)}┘")
