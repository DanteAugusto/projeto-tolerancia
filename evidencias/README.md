# Evidências — Parte 3

Script em Python para rodar a carga com as 4 falhas ligadas contra `BASELINE` e `FAULT-TOLERANT` e comparar os resultados.

## Requisitos

- `python3` (só biblioteca padrão)
- `docker` (Compose v2) e `git`

## Como rodar

Na raiz do repositório:

```bash
git fetch origin --tags
python3 evidencias/experimento.py
```

Para rodar só uma tag ou testar com menos compras:

```bash
python3 evidencias/experimento.py baseline
python3 evidencias/experimento.py fault-tolerant
python3 evidencias/experimento.py --compras 40 --out-dir /tmp/demo
```

## Configuração padrão

- `120` compras, `4` workers simultâneos (ondas a cada `1.8s`, ~54s mínimo de janela)
- `GET /flight`: `p=0.07`, `ttl=5s`
- `GET /convert`: `p=0.10`, `ttl=3s`
- `POST /sell`: `p=0.03`, `ttl=6s`
- `POST /bonus`: `p=0.12`, `ttl=5s`

## Arquivos gerados

- `evidencias/baseline/` e `evidencias/fault-tolerant/`: `compras.csv`, `sales.json`, `logs.jsonl`, `metricas.json`, `resumo.txt` e `mecanismos-em-acao.txt`
- `evidencias/comparacao.md`: resumo comparativo das duas execuções
