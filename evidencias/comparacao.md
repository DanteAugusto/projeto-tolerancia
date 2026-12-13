# Comparacao Parte 3: `BASELINE` vs `FAULT-TOLERANT`

- **BASELINE:** tag `BASELINE` (`3b9830c`), em `2026-12-13T21:48:57Z`
- **FAULT-TOLERANT:** tag `FAULT-TOLERANT` (`d479deb`), em `2026-12-13T21:50:28Z`
- **Maquina:** Linux 6.6.87.2-microsoft-standard-WSL2 (x86_64) | 12 cores, RAM 7.6 GB | Docker version 28.5.2, build ecc6942
- **Carga:** 120 compras, concorrencia = 4 workers, cadencia = 1.8 s/onda, prazo = 5000 ms
- **Falhas simultaneas:** `flight` (0.07, 5s), `convert` (0.1, 3s), `sell` (0.03, 6s), `bonus` (0.12, 5s)

## Comparacao

| Medida | BASELINE | FAULT-TOLERANT |
|---|---|---|
| Compras tentadas | 120 | 120 |
| Compras concluidas (201) | 53 | 51 (2 normais, 49 degradadas) |
| Respostas por codigo | `201`: 53, `400`: 8, `500`: 59 | `200`: 18, `201`: 51, `503`: 51 |
| Tempo de resposta: medio / p95 / maximo | 2193.3 / 5807 / 11272 ms | 647.7 / 2508 / 2516 ms |
| Compras que passaram do prazo (> 5000 ms) | 28 | 0 |
| Vendas com valor invalido em `/sales` | 8 | 0 |
| Assentos consumidos sem venda registrada | 54 (107 vs 53) | 18 (69 vs 51) |
| Bonus devidos x bonus creditados | 107 (assentos) / 53 (vendas) x 53 | 51 (vendas) x 51 |

## Falhas observadas nos logs

| Falha | BASELINE | FAULT-TOLERANT |
|---|---|---|
| tempo | 31 | 15 |
| resposta | 40 | 22 |
| omissao | 7 | 18 |
| crash | 5 | 5 |

## Acoes dos mecanismos (`FAULT-TOLERANT`)

- `flight_cache`: 65
- `flight_shed`: 0
- `exchange_invalid`: 22
- `exchange_cache`: 70
- `exchange_shed`: 14
- `sell_unknown`: 18
- `sell_shed`: 37
- `bonus_enqueued`: 26
- `bonus_delivered`: 26
- `bonus_retry_later`: 2
- `cb_open_blocks`: 161

## Degradacoes declaradas (`FAULT-TOLERANT`)

- `bonus-deferred`: 26
- `exchange-rate-cache`: 39
- `flight-price-cache`: 28
- `sell-outcome-unknown`: 18
