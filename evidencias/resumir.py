#!/usr/bin/env python3
"""Summarize one evidence run or compare the two version summaries."""

import argparse
import csv
import json
import math
from collections import Counter
from typing import Any, Dict, Iterator


def objects(value: Any) -> Iterator[Dict[str, Any]]:
    if isinstance(value, dict):
        yield value
        for child in value.values():
            yield from objects(child)
    elif isinstance(value, list):
        for child in value:
            yield from objects(child)


def read_json(path: str) -> Any:
    with open(path, encoding="utf-8") as stream:
        return json.load(stream)


def summarize(args: argparse.Namespace) -> Dict[str, Any]:
    with open(args.requests, encoding="utf-8") as stream:
        requests = [
            {
                **row,
                "id": int(row["id"]),
                "curl_exit": int(row["curl_exit"]),
                "response_seconds": float(row["response_seconds"]),
            }
            for row in csv.DictReader(stream, delimiter="\t")
        ]

    sales_payload = read_json(args.sales)
    sales = [
        item
        for item in objects(sales_payload)
        if item.get("user") == args.user
    ]
    invalid_sales = 0
    for sale in sales:
        usd = sale.get("valueUSD")
        brl = sale.get("valueBRL")
        if not isinstance(usd, (int, float)) or not isinstance(brl, (int, float)) or usd <= 0:
            invalid_sales += 1
            continue
        rate = brl / usd
        if not args.min_rate <= rate <= args.max_rate:
            invalid_sales += 1

    points_payload = read_json(args.points)
    entries = points_payload.get("entries", []) if isinstance(points_payload, dict) else []
    credited = len(entries) if isinstance(entries, list) else 0

    statuses = Counter(str(item.get("http_status", "000")) for item in requests)
    times = sorted(float(item.get("response_seconds", 0)) for item in requests)
    percentile_95 = times[max(0, math.ceil(len(times) * 0.95) - 1)] if times else None
    deadline_ms = args.deadline_ms
    over_deadline = sum(seconds * 1000 > deadline_ms for seconds in times)

    consumed = None
    unregistered = None
    if args.seats_after != "null":
        consumed = args.seats_before - int(args.seats_after)
        unregistered = max(0, consumed - len(sales))

    faults = Counter()
    mechanism_events = Counter()
    try:
        with open(args.logs, encoding="utf-8") as stream:
            for line in stream:
                try:
                    event = json.loads(line)
                except json.JSONDecodeError:
                    continue
                cid = str(event.get("cid", ""))
                if not cid.startswith("bench-") or cid.endswith("-inventory"):
                    continue
                event_name = event.get("event")
                if event_name == "falha.disparada":
                    faults[str(event.get("tipo", "desconhecida"))] += 1
                if isinstance(event_name, str) and (
                    event_name.startswith("flight.")
                    or event_name.startswith("exchange.")
                    or event_name.startswith("sell.")
                    or event_name.startswith("bonus.outbox.")
                ):
                    mechanism_events[event_name] += 1
    except FileNotFoundError:
        pass

    result = {
        "attempted": len(requests),
        "completed_201": statuses.get("201", 0),
        "status_counts": dict(sorted(statuses.items())),
        "response_seconds": {
            "mean": sum(times) / len(times) if times else None,
            "p95_nearest_rank": percentile_95,
            "max": max(times) if times else None,
        },
        "over_deadline": {
            "deadline_ms": deadline_ms,
            "count": over_deadline,
        },
        "invalid_sales": invalid_sales,
        "sales_registered": len(sales),
        "seats_consumed": consumed,
        "seats_consumed_without_sale": unregistered,
        "bonuses_due": len(sales),
        "bonuses_credited": credited,
        "fault_triggers_by_type": dict(sorted(faults.items())),
        "each_fault_triggered_at_least_twice": all(
            faults.get(kind, 0) >= 2
            for kind in ("tempo", "omissao", "resposta", "crash")
        ),
        "mechanism_events": dict(sorted(mechanism_events.items())),
    }

    with open(args.output, "w", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, ensure_ascii=False)
        stream.write("\n")

    with open(args.csv, "w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(
            stream,
            fieldnames=["id", "cid", "user", "http_status", "curl_exit", "response_seconds"],
        )
        writer.writeheader()
        writer.writerows(requests)

    status_text = ", ".join(
        f"{code}={count}" for code, count in sorted(statuses.items())
    ) or "(nenhuma resposta)"
    text = [
        f"Compras tentadas: {result['attempted']}",
        f"Compras concluídas (201): {result['completed_201']}",
        f"Respostas por código: {status_text}",
        (
            "Tempo de resposta (s): "
            f"médio={format_number(result['response_seconds']['mean'])}, "
            f"p95={format_number(result['response_seconds']['p95_nearest_rank'])}, "
            f"máximo={format_number(result['response_seconds']['max'])}"
        ),
        f"Compras acima de {deadline_ms} ms: {over_deadline}",
        f"Vendas com valor inválido: {invalid_sales}",
        f"Assentos consumidos: {consumed if consumed is not None else 'não medido'}",
        f"Assentos consumidos sem venda registrada: {unregistered if unregistered is not None else 'não medido'}",
        f"Bônus devidos (vendas registradas): {len(sales)}",
        f"Bônus creditados: {credited}",
        f"Disparos das falhas (tipo): {dict(sorted(faults.items()))}",
        "Cada falha disparou pelo menos duas vezes: "
        + ("sim" if result["each_fault_triggered_at_least_twice"] else "NÃO — ajuste p/TTL ou repita"),
        f"Eventos de mecanismo correlacionados: {dict(sorted(mechanism_events.items()))}",
    ]
    write_text(args.text, "\n".join(text) + "\n")
    return result


def format_number(value: Any) -> str:
    return "não medido" if value is None else f"{value:.3f}"


def write_text(path: str, text: str) -> None:
    with open(path, "w", encoding="utf-8") as stream:
        stream.write(text)


def compare(args: argparse.Namespace) -> None:
    baseline = read_json(args.baseline)
    fault_tolerant = read_json(args.fault_tolerant)

    rows = [
        ("Compras tentadas", baseline["attempted"], fault_tolerant["attempted"]),
        ("Compras concluídas (201)", baseline["completed_201"], fault_tolerant["completed_201"]),
    ]
    status_codes = ("409", "500", "502", "503", "504", "000")
    for code in status_codes:
        rows.append(
            (
                f"Respostas HTTP {code}" if code != "000" else "Sem resposta (000)",
                baseline["status_counts"].get(code, 0),
                fault_tolerant["status_counts"].get(code, 0),
            )
        )
    rows.extend(
        [
            (
                "Tempo médio (s)",
                baseline["response_seconds"]["mean"],
                fault_tolerant["response_seconds"]["mean"],
            ),
            (
                "Tempo p95 (s)",
                baseline["response_seconds"]["p95_nearest_rank"],
                fault_tolerant["response_seconds"]["p95_nearest_rank"],
            ),
            (
                "Tempo máximo (s)",
                baseline["response_seconds"]["max"],
                fault_tolerant["response_seconds"]["max"],
            ),
            ("Compras acima do prazo", baseline["over_deadline"]["count"], fault_tolerant["over_deadline"]["count"]),
            ("Vendas com valor inválido", baseline["invalid_sales"], fault_tolerant["invalid_sales"]),
            (
                "Assentos consumidos sem venda",
                baseline["seats_consumed_without_sale"],
                fault_tolerant["seats_consumed_without_sale"],
            ),
            ("Bônus devidos", baseline["bonuses_due"], fault_tolerant["bonuses_due"]),
            ("Bônus creditados", baseline["bonuses_credited"], fault_tolerant["bonuses_credited"]),
        ]
    )

    with open(args.output, "w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["Métrica", "BASELINE", "FAULT-TOLERANT"])
        writer.writerows(rows)

    lines = [
        "| Medida | BASELINE | FAULT-TOLERANT |",
        "|---|---:|---:|",
    ]
    for label, baseline_value, ft_value in rows:
        lines.append(
            f"| {label} | {format_comparison(baseline_value)} | {format_comparison(ft_value)} |"
        )
    write_text(args.text, "\n".join(lines) + "\n")


def format_comparison(value: Any) -> str:
    if value is None:
        return "não medido"
    if isinstance(value, float):
        return format_number(value)
    return str(value)


def count_sales(args: argparse.Namespace) -> None:
    payload = read_json(args.sales)
    sales = [
        item
        for item in objects(payload)
        if item.get("user") is not None
        and (args.user is None or item.get("user") == args.user)
    ]
    print(len(sales))


def count_points(args: argparse.Namespace) -> None:
    payload = read_json(args.points)
    if not isinstance(payload, dict) or not isinstance(payload.get("entries"), list):
        raise SystemExit("Resposta de /points inválida: esperado objeto com entries (lista).")
    print(len(payload["entries"]))


def read_seats(args: argparse.Namespace) -> None:
    payload = read_json(args.inventory)
    if not isinstance(payload, dict) or not isinstance(payload.get("seatsAvailable"), int):
        raise SystemExit("Resposta de /flight inválida: seatsAvailable não é inteiro.")
    print(payload["seatsAvailable"])


def main() -> None:
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)

    sales_parser = subparsers.add_parser("count-sales")
    sales_parser.add_argument("--sales", required=True)
    sales_parser.add_argument("--user")

    points_parser = subparsers.add_parser("count-points")
    points_parser.add_argument("--points", required=True)

    seats_parser = subparsers.add_parser("read-seats")
    seats_parser.add_argument("--inventory", required=True)

    summarize_parser = subparsers.add_parser("summarize")
    summarize_parser.add_argument("--requests", required=True)
    summarize_parser.add_argument("--sales", required=True)
    summarize_parser.add_argument("--points", required=True)
    summarize_parser.add_argument("--logs", required=True)
    summarize_parser.add_argument("--user", required=True)
    summarize_parser.add_argument("--seats-before", type=int, required=True)
    summarize_parser.add_argument("--seats-after", required=True)
    summarize_parser.add_argument("--deadline-ms", type=int, required=True)
    summarize_parser.add_argument("--min-rate", type=float, required=True)
    summarize_parser.add_argument("--max-rate", type=float, required=True)
    summarize_parser.add_argument("--output", required=True)
    summarize_parser.add_argument("--csv", required=True)
    summarize_parser.add_argument("--text", required=True)

    compare_parser = subparsers.add_parser("compare")
    compare_parser.add_argument("--baseline", required=True)
    compare_parser.add_argument("--fault-tolerant", required=True)
    compare_parser.add_argument("--output", required=True)
    compare_parser.add_argument("--text", required=True)

    args = parser.parse_args()
    if args.command == "summarize":
        summarize(args)
    elif args.command == "count-sales":
        count_sales(args)
    elif args.command == "count-points":
        count_points(args)
    elif args.command == "read-seats":
        read_seats(args)
    else:
        compare(args)


if __name__ == "__main__":
    main()
