# IMDTravel — Tolerância a Falhas (Parte 1 · BASELINE e Parte 2 · FAULT-TOLERANT)

Implementação do serviço orquestrador **IMDTravel** para o projeto da disciplina de Tolerância a
Falhas (DIMAp/UFRN).

- **Tag `BASELINE` (Parte 1):** versão sem mecanismos de tolerância a falhas, usada como linha de
  comparação no Passo 1 da Parte 2.
- **Tag `FAULT-TOLERANT` (Parte 2):** adiciona tolerância a falhas **somente no `IMDTravel`**
  (sem replicação de containers e sem alterar `AirlinesHub`, `Exchange` ou `Fidelity`), garantindo
  as propriedades **P1–P7** descritas em `docs/parte2-especificacao.md`.

## Equipe

- **Paulo Vitor Lima Borges**
- **Jamilly Emilly da Silva Campelo**
- **Dante Augusto Bezerra Pinto**

## Stack e Arquitetura

- **Linguagem / Framework:** Java 21 + Spring Boot 4.1.2 (`spring-boot-starter-webmvc`, `spring-boot-starter-restclient`, `resilience4j-spring-boot3:2.2.0` + `spring-boot-starter-aspectj`)
- **Observabilidade:** `X-Correlation-Id` propagado nas 4 chamadas + logs JSON estruturados em `stdout` (`ts`, `svc`, `cid`, `event`, `ms`)
- **Persistência local (volume `sales-data` em `/data`):**
  - `/data/sales.jsonl` — vendas confirmadas (`GET /sales`)
  - `/data/flight-cache.json` — cache local de preço de voos com timestamp `cachedAt` e TTL declarado
  - `/data/exchange-cache.json` — cache local da última taxa válida de câmbio com timestamp `cachedAt` e TTL declarado
  - `/data/bonus-outbox.jsonl` — fila persistente (`PENDING`/`SENT`) para bônus adiados do Fidelity
- **Sem replicação:** 4 containers (1 por serviço), subindo via `docker compose up`. Nenhum padrão dependente de múltiplas cópias (`#21 Voting`, `#36 Failover`, `#51 Share the Load`, `#57 Error Correcting Code`) foi utilizado.

```
cliente ──POST /buyTicket──▶ IMDTravel ──1. GET  /flight ──▶ AirlinesHub  (Tempo)
                                │      ──2. GET  /convert──▶ Exchange     (Resposta)
                                │      ──3. POST /sell   ──▶ AirlinesHub  (Omissão)
                                │      ──4. POST /bonus  ──▶ Fidelity     (Crash)
                                ▼
           /data/ (sales.jsonl, flight-cache.json, exchange-cache.json, bonus-outbox.jsonl)
```

## Como cada falha dos 4 endpoints é tratada

Baseado em **Hanmer (2007)** (*Patterns for Fault Tolerant Software*, caps. 4–7) e **Nygard (2018)** (*Release It!*):

1. **`GET /flight` (`AirlinesFlightGateway` · Tempo):**
   - `airlinesFlightClient` aplica timeout de leitura (`800 ms`, `#17`, `#19`). Em atraso ou falha, o `@CircuitBreaker(name = "flight")` registra a falha e aciona `fallbackPrice`.
   - Se houver preço em `/data/flight-cache.json` dentro de `IMDTRAVEL_FLIGHT_CACHE_MAX_AGE_SEC` (`300 s`), segue para o `POST /sell` (`#33`, `#47`) declarando `"flight-price-cache"` (`#56`). Sem cache válido, retorna `503`. `404` é ignorado pelo disjuntor.

2. **`GET /convert` (`ExchangeGateway` · Resposta):**
   - `exchangeClient` aplica timeouts (`300 ms`/`600 ms`) e lê a resposta como `JsonNode`, validando número finito dentro de `[5.00, 6.00]` (`#13`, `#14`).
   - Variantes corrompidas (`0`, negativo, `10^k`, `"5,50"`, `"NaN"`, `"abc"`, `""`) são descartadas sem contaminar o cache nem `/sales` (`#41`), registram falha no `@CircuitBreaker(name = "exchange")` e recorrem ao `/data/exchange-cache.json` se dentro de `120 s` (`"exchange-rate-cache"`). Sem cache válido, retorna `503`.

3. **`POST /sell` (`AirlinesSellGateway` · Omissão):**
   - `airlinesSellClient` usa `JdkClientHttpRequestFactory` (`java.net.http.HttpClient`) com timeouts `300 ms`/`1700 ms` — **evitando o retry implícito de `POST` em EOF do `HttpURLConnection` (`sun.net.http.retryPost`)** — e **zero retries** no código (**P3**, `#35`).
   - Sob omissão/timeout após envio: `@CircuitBreaker(name = "sell")` contabiliza falha, retorna `SellResult.unknown()`, não grava em `/sales` nem envia bônus, e o controller devolve **HTTP `200`** com `"sell-outcome-unknown"` (**P4**, `#56`).
   - `404` e `409` são ignorados pelo disjuntor. Com o disjuntor `OPEN` (`CallNotPermittedException`), devolve **`503`** rápido sem chamar `/sell` nem consumir assentos (**P7**).

4. **`POST /bonus` (`FidelityBonusGateway` + `BonusOutbox` · Crash):**
   - A venda confirmada é gravada em `/sales` **antes** da chamada ao Fidelity (`#54`).
   - `fidelityClient` (`JdkClientHttpRequestFactory`, timeouts `300 ms`/`400 ms`) tenta `POST /bonus`; em falha/crash ou `@CircuitBreaker(name = "fidelity")` aberto, `fallbackBonus` enfileira em `/data/bonus-outbox.jsonl` (`PENDING`, `#43`, `#46`, `#37/#39`) e a compra retorna **`201`** com `"bonus-deferred"` (**P5**).
   - O worker `@Scheduled` do `BonusOutbox` checa `GET /health` do Fidelity (`#16 Heartbeat`) e, ao detectar recuperação, envia cada item pendente uma única vez com o `X-Correlation-Id` original, marca como `SENT` em disco atomicamente e fecha o disjuntor `fidelity` (**P5**, **P7**).

## Resposta da compra (`POST /buyTicket`) e degradações

A resposta mantém os 9 campos da Parte 1 e adiciona `degraded` (`boolean`) e `degradations` (`List<String>`):

- `flight-price-cache` — preço de `(voo, dia)` obtido do cache dentro de `IMDTRAVEL_FLIGHT_CACHE_MAX_AGE_SEC`.
- `exchange-rate-cache` — taxa de câmbio obtida do cache dentro de `IMDTRAVEL_EXCHANGE_CACHE_MAX_AGE_SEC`.
- `bonus-deferred` — Fidelity indisponível; bônus persistido em `/data/bonus-outbox.jsonl`.
- `sell-outcome-unknown` — `POST /sell` sofreu omissão/timeout após envio (resposta **HTTP `200`**).

| Situação | HTTP | `degraded` | Grava em `/sales`? |
|---|:---:|:---:|:---:|
| Compra confirmada sem degradação | `201` | `false` | Sim |
| Compra confirmada com cache e/ou bônus adiado | `201` | `true` | Sim |
| `POST /sell` sem confirmação (Omissão) | `200` | `true` (`sell-outcome-unknown`) | Não |
| Sem assento / voo inexistente | `409` / `404` | — | Não |
| Falha antes de `/sell` ou disjuntor `sell` aberto | `503` | — | Não |

## Parâmetros configuráveis (`docker-compose.yml`) e justificativas

| Variável | Padrão | Justificativa |
|---|---|---|
| `IMDTRAVEL_FLIGHT_CONNECT_TIMEOUT_MS` / `READ_TIMEOUT_MS` | `300` / `800` | Rede Docker local; `GET /flight` normal leva `< 50 ms` e corta atrasos de *Tempo* (`>= 3 s`) (**P1**). |
| `IMDTRAVEL_FLIGHT_CACHE_MAX_AGE_SEC` | `300` | Preço de `(voo, dia)` é determinístico; 5 min tolera janelas e reinícios com validade explícita (**P6**). |
| `IMDTRAVEL_FLIGHT_CACHE_FILE` | `/data/flight-cache.json` | Cache persistido no volume `sales-data`, sobrevivendo ao `restart imdtravel` (`#39`). |
| `IMDTRAVEL_FLIGHT_CB_*` (`WINDOW`/`MIN`/`RATE`/`WAIT`/`HALF`) | `6` / `3` / `50` / `5s` / `2` | Abre sob falha persistente de `/flight` e reavalia automaticamente após `5s` (**P7**). |
| `IMDTRAVEL_EXCHANGE_CONNECT_TIMEOUT_MS` / `READ_TIMEOUT_MS` | `300` / `600` | Rede Docker local; falha rápido sob `docker pause` (**P1**). |
| `IMDTRAVEL_EXCHANGE_MIN_RATE` / `MAX_RATE` | `5.00` / `6.00` | Faixa válida declarada no contrato do Exchange (**P2**, `#14`). |
| `IMDTRAVEL_EXCHANGE_CACHE_MAX_AGE_SEC` | `120` | Taxa muda ±0,3% / 10 s; 2 min preserva precisão e expira explicitamente (**P6**). |
| `IMDTRAVEL_EXCHANGE_CACHE_FILE` | `/data/exchange-cache.json` | Cache persistido em `/data` (`#39`). |
| `IMDTRAVEL_EXCHANGE_CB_*` (`WINDOW`/`MIN`/`RATE`/`WAIT`/`HALF`) | `6` / `3` / `50` / `5s` / `2` | Quarentena automática para o Exchange corrompido (**P7**). |
| `IMDTRAVEL_SELL_CONNECT_TIMEOUT_MS` / `READ_TIMEOUT_MS` | `300` / `1700` | Acima de `SELL_MAX_MS=900 ms` (`#19`), abaixo da omissão (`5 s`), mantendo soma total `< 5000 ms` (**P1**). |
| `IMDTRAVEL_SELL_CB_*` (`WINDOW`/`MIN`/`RATE`/`WAIT`/`HALF`) | `6` / `2` / `60` / `5s` / `1` | Abre após 2 omissões protegendo estoque/threads e faz 1 única sonda em `HALF_OPEN` (**P3**, **P7**). |
| `IMDTRAVEL_BONUS_CONNECT_TIMEOUT_MS` / `READ_TIMEOUT_MS` | `300` / `400` | Tentativa síncrona curta; se falhar, cai no `BonusOutbox` (**P1**, **P5**). |
| `IMDTRAVEL_BONUS_OUTBOX_FILE` | `/data/bonus-outbox.jsonl` | Checkpoint persistente (`PENDING`/`SENT`) em volume independente (`#37`, `#39`). |
| `IMDTRAVEL_BONUS_WORKER_INTERVAL_MS` | `1000` | Verifica `/health` (`#16`) e drena pendentes logo após a volta do Fidelity (**P5**). |
| `IMDTRAVEL_BONUS_CB_*` (`WINDOW`/`MIN`/`RATE`/`WAIT`/`HALF`) | `6` / `2` / `60` / `5s` / `1` | Evita bater no Fidelity durante Crash e fecha automaticamente ao recuperar (**P7**). |

## Tabela de Rastreabilidade (P1–P7)

| Falha tolerada | Estratégia adotada (padrão do catálogo) | Onde está no código | Teste que demonstra |
|---|---|---|---|
| **P1** — Prazo total (`<= 5000 ms`, incl. dependência pausada) | Hanmer `#17` Acknowledgement, `#18` Watchdog, `#19` Limiar Realista; Nygard *Timeout* | `ClientsConfig.java` (timeouts nos 4 clients com soma `< 5000 ms`) | `FullSystemResilienceTest#p1_worstCaseAllFourEndpointsHangingMustStillFinishUnder5000ms`, `AirlinesSellGatewayIntegrationTest#p1_p3_p4_...`, `testes-parte2.sh` (seção 1 com `docker pause`) |
| **P2** — Nenhum valor inválido (`rate` fora de `[5.0, 6.0]` ou não numérico) | Hanmer `#13` Barreira de Contenção, `#14` Verificação Completa de Parâmetros, `#41` Reinicialização de Dados | `ExchangeGateway.java` (`parseAndValidate`) | `ExchangeGatewayTest#p2_shouldRejectAllCorruptedExchangeRateVariants`, `ExchangeGatewayIntegrationTest`, `./cenario.sh resposta` |
| **P3** — No máximo 1 assento por compra | Hanmer `#35` Limite de Tentativas (`0` retries em operação não idempotente) | `AirlinesSellGateway.java`, `ClientsConfig.java` (`JdkClientHttpRequestFactory` sem retry implícito de POST em EOF) | `AirlinesSellGatewayIntegrationTest#p1_p3_p4_...`, `AirlinesSellGatewayIntegrationTest#p3_airlinesSellClientMustNotSilentlyRetryPostOnCleanTcpEofAfterKeepAlive`, `./cenario.sh omissao` |
| **P4** — Resposta honesta (`201` só confirmada; `200` sob incerteza; degradação declarada) | Hanmer `#56` Dado Marcado, `#17` Acknowledgement, `#30` Manipulador de Erros | `BuyTicketResponse.java`, `AirlinesSellGateway.java`, `IMDTravelService.java`, `IMDTravelController.java` | `IMDTravelControllerTest`, `AirlinesSellGatewayIntegrationTest#p1_p3_p4_...`, `AirlinesSellGatewayIntegrationTest#p4_conflict409ShouldPropagateAndNotOpenCircuitBreaker`, `testes-parte2.sh` (seção 3) |
| **P5** — Fidelity não é essencial + bônus exatamente 1× | Hanmer `#43` Trabalho Adiável, `#46` Fila de Recursos, `#33` Roll-Forward, `#54` Terminar o que Já Começou, `#37/#39` Checkpoint em Volume, `#16` Heartbeat | `FidelityBonusGateway.java`, `BonusOutbox.java`, `IMDTravelService.java`, `ImdTravelApplication.java` | `FidelityBonusGatewayIntegrationTest#p5_p7_shouldCompletePurchasesDuringFidelityCrashOpenCircuitAndDeliverExactlyOnceEvenWithMidDrainCrash`, `FullSystemResilienceTest#concurrencyStorm_...`, `./cenario.sh crash`, `testes-parte2.sh` (seção 4) |
| **P6** — Compra possível sob Tempo e Resposta com idade máxima declarada | Hanmer `#47` Controles Automáticos Expansivos (cache), `#33` Roll-Forward, `#39` Armazenamento Remoto, `#56` Dado Marcado | `AirlinesFlightGateway.java`, `ExchangeGateway.java` | `AirlinesFlightGatewayIntegrationTest#p6_p7_...`, `ExchangeGatewayTest#p6_...`, `FullSystemResilienceTest#combinedFaults_...`, `testes-parte2.sh` (seção 2) |
| **P7** — Falha rápida e volta sozinha | Hanmer `#1` Unidades de Mitigação, `#10` Observador de Falhas, `#20` Métricas Existentes, `#27` Contador com Vazamento, `#28` Quarentena, `#44` Reavaliar Decisão, `#48` Controles Protetivos; Nygard *Circuit Breaker* | `AirlinesFlightGateway.java`, `ExchangeGateway.java`, `AirlinesSellGateway.java`, `FidelityBonusGateway.java`, `application.yaml` | `AirlinesFlightGatewayIntegrationTest`, `ExchangeGatewayIntegrationTest`, `AirlinesSellGatewayIntegrationTest#p7_...`, `FidelityBonusGatewayIntegrationTest#p5_p7_...`, `testes-parte2.sh` (seção 3) |

## Como executar e testar

Pré-requisitos: Docker com Compose v2, `bash`, `curl` e `jq`.

```bash
# Subir todos os serviços (dependências na tag parte2, falhas desligadas por padrão)
docker compose up -d --build --wait

# 1. Testes unitários, integração e estresse (P1..P7 sem Docker)
cd IMDTravel && ./mvnw test && cd ..

# 2. Regressão funcional da Parte 1
./testes.sh --reiniciar

# 3. Cenários oficiais de injeção de falhas
./cenario.sh normal
./cenario.sh tempo
./cenario.sh omissao
./cenario.sh resposta
./cenario.sh crash

# 4. Suíte automatizada da Parte 2 (inclui docker pause para P1 e verificação de P2..P7)
./testes-parte2.sh
```

## Comparação BASELINE × FAULT-TOLERANT (Parte 3)

O comparador usa worktrees temporárias das tags, sem trocar o checkout de trabalho:

```bash
bash ./evidencias/comparar-versoes.sh
```

Requer Git, Docker Compose v2, `curl`, Python 3 e Bash. Execute em uma máquina
com o Docker funcionando. O script executa 100 compras por versão em lotes de 10,
com as quatro falhas habilitadas; usa os mesmos valores, catálogo e imagens
`parte2` nas duas rodadas. As probabilidades padrão são `0.30` para permitir que
parte das compras avance até o endpoint de bônus; os TTLs padrão são 3 s (flight),
5 s (sell), 0 s (convert) e 10 s (bonus). Confira no resumo que cada falha disparou
pelo menos duas vezes. Para alterar a carga ou os parâmetros sem editar o script:

```bash
PURCHASES=120 CONCURRENCY=12 CATALOG_SEATS=150 \
FAULT_FLIGHT_P=0.30 FAULT_FLIGHT_TTL_SEC=3 \
FAULT_SELL_P=0.30 FAULT_SELL_TTL_SEC=5 \
FAULT_CONVERT_P=0.30 FAULT_CONVERT_TTL_SEC=0 \
FAULT_BONUS_P=0.30 FAULT_BONUS_TTL_SEC=10 \
bash ./evidencias/comparar-versoes.sh
```

O aquecimento é feito sem falhas; em seguida, o script remove apenas os registros
de venda e outbox desse aquecimento, preserva os caches, recria as dependências
para repor estoque/pontos e inicia a medição com `/sales` vazio. Cada rodada usa um
nome de projeto e volume Compose próprios; containers e volumes temporários são
removidos no fim, enquanto os resultados permanecem em
`evidencias/resultados/<run-id>/`. A composição atual é usada para ambas as tags,
com o contexto de build do IMDTravel apontado para cada worktree, garantindo as
mesmas imagens `parte2` e configuração de injeção nas duas execuções.

Cada versão gera `compras.csv`, respostas individuais, `logs.jsonl`,
`logs-correlacionados.txt` e `resumo.json`/`resumo.txt`. O diretório da execução
também contém `comparacao.csv` e `comparacao.txt` com as métricas lado a lado,
além de `parametros.txt` e `execucao.log` para registrar as configurações e a
saída do próprio script.
