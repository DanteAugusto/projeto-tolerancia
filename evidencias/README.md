# Evidencias da Parte 3 (`BASELINE` vs `FAULT-TOLERANT`)

Executa o mesmo procedimento contra as tags `BASELINE` e `FAULT-TOLERANT` com as 4 falhas ligadas simultaneamente, sem editar o codigo do `IMDTravel`.

## Requisitos

- `python3` (biblioteca padrao, sem `pip install`)
- `docker` (Compose v2 rodando) e `git`

## Como rodar

Na raiz do repositorio (com as tags atualizadas via `git fetch origin --tags`):

```bash
# Execucao oficial completa (120 compras, 4 workers, ambas as tags)
python3 evidencias/experimento.py
```

Outras opcoes:

```bash
# Rodar apenas uma versao
python3 evidencias/experimento.py baseline
python3 evidencias/experimento.py fault-tolerant

# Demo rapida para gravacao do video (nao sobrescreve evidencias/)
python3 evidencias/experimento.py --compras 40 --out-dir /tmp/demo-video
```

## Parametros padrao (identicos nas duas versoes)

- Carga: `120` compras, `4` workers simultaneos, pausa de `0.3s` por worker, prazo P1 de `5000 ms`
- Falhas simultaneas (`IMAGE_TAG=parte2`):
  - `GET /flight` (Tempo): `FAULT_FLIGHT_P=0.25`, `FAULT_FLIGHT_TTL_SEC=6`
  - `GET /convert` (Resposta): `FAULT_CONVERT_P=0.30`, `FAULT_CONVERT_TTL_SEC=4`
  - `POST /sell` (Omissao): `FAULT_SELL_P=0.15`, `FAULT_SELL_TTL_SEC=6`
  - `POST /bonus` (Crash): `FAULT_BONUS_P=0.20`, `FAULT_BONUS_TTL_SEC=6`

## Saidas geradas

- `evidencias/baseline/` e `evidencias/fault-tolerant/`:
  - `compras.csv`, `sales.json`, `logs.jsonl`
  - `metricas.json`, `resumo.txt`, `mecanismos-em-acao.txt`
- `evidencias/comparacao.md`: tabela comparativa pronta (Secao 3.3 da especificacao)
