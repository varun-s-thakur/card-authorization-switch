# Card authorization switch

[![build](https://github.com/varun-s-thakur/card-authorization-switch/actions/workflows/build.yml/badge.svg)](https://github.com/varun-s-thakur/card-authorization-switch/actions/workflows/build.yml)

When a card is used in a shop, the shop's bank (the acquirer) asks the card's bank (the issuer) whether the purchase is
all right. A switch sits between them: it finds the right issuer, passes the question on and brings the answer back. This is a
small one. It speaks ISO 8583 over TCP, keeps its state in PostgreSQL, and comes with a simulated acquirer, simulated issuers
and a console in the browser that shows what it is doing.

Most of the work is in what happens when something breaks. An issuer that does not answer may still have taken the money, so
the switch has to undo a purchase whose outcome it does not know, and keep trying until the issuer confirms it.

**Built from public knowledge of ISO 8583 only** (the 1987 message layout, a subset of 16 fields). It follows no real network's private
variant. All card numbers are generated test numbers that start with `99`. This is not a product, and it must not see a real card.

![The console while one issuer is down: six live figures, two charts, ISSUER_A up and ISSUER_B down with 12 advices waiting](docs/images/console-overview.png)

## How it fits together

```mermaid
flowchart LR
    A["Acquirer<br/>(acquirer-sim)"] <-- "ISO 8583 over TCP<br/>0100 / 0110, 0400 / 0410" --> S["Switch"]
    S <-- "cards 990001…" --> IA["Issuer A<br/>(issuer-sim)"]
    S <-- "cards 990002…" --> IB["Issuer B<br/>(issuer-sim)"]
    S <-- "journal, routes,<br/>reversals to send" --> DB[("PostgreSQL")]
    P["Prometheus"] -- "reads /metrics" --> S
    G["Grafana"] --> P
    B["Browser<br/>(console)"] --> AD["admin<br/>(read-only API)"]
    AD --> P
    AD -- "reads" --> DB
```

What happens when an issuer does not answer:

```mermaid
sequenceDiagram
    participant A as Acquirer
    participant S as Switch
    participant DB as PostgreSQL
    participant I as Issuer
    A->>S: 0100 purchase
    S->>DB: commit FORWARDED
    S->>I: 0100
    Note over S,I: 10 s without an answer
    S->>DB: commit TIMED_OUT and the reversal
    S->>A: 0110, code 68
    loop until the issuer confirms it
        S->>I: 0420 reversal, then 0421
    end
    I->>S: 0430, code 00
    S->>DB: commit REVERSED
```

The rules behind it:

- **Store it, then send it.** A state is committed before the message that reflects it goes out. If the commit fails, nothing is sent.
- **`91` or `68`.** `91` means the request never left the switch, so there is nothing to undo. `68` means it may have reached the issuer,
  so a reversal is queued in the same commit.
- **Never twice.** A copy of a request gets the answer of the first and is not forwarded. A unique index in the database makes sure.
- **An issuer is up only while it answers.** One that goes silent is down 25 s after its last message. Its purchases then get `91` at once, and its
  reversals wait until it is back. The other issuer is not affected.
- **A reversal is repeated until it is confirmed.** If the issuer refuses it ten times, it is set aside for a person to look at, with an alert.
- **Everything has a limit:** every queue, wait and database call. One exception is on purpose: no reversal is ever turned away.
- **Card numbers** are encrypted in the database (AES-256-GCM) and masked in every log line.

## Run it

You need Docker with Compose, and free ports 3000, 5433, 8080, 8583, 9090 and 9464. In PowerShell, or in a shell on Linux or macOS (on Windows
not in Git Bash, which rewrites the path in the third line):

```
git clone https://github.com/varun-s-thakur/card-authorization-switch.git
cd card-authorization-switch
docker run --rm -v "${PWD}:/repo" postgres:18.7-alpine3.24 sh /repo/demo/make-env.sh /repo/.env
docker compose up -d --wait
```

The third line writes a `.env` with new random test keys and passwords. The last one builds the programs and starts everything. The
first time it also downloads the base images, so it takes longer. Tried with Docker 29 and Compose 5.

Now send a purchase to each issuer:

```
docker compose run --rm acquirer-sim authorize --host switch --bin 99000101
docker compose run --rm acquirer-sim authorize --host switch --bin 99000201
```

```
sent 0100 stan=104492 card=990001******4443 amount=1000
recv 0110 stan=104492 rc=00 matched (148 ms)
authorize ok: 1/1 answered, 1 approved
```

`rc=00` is an approval. If the first one says `91`, the switch has not heard from the issuer yet: send it again.

### The console

Open <http://127.0.0.1:8080>. It has four screens, and it only reads:

- **Overview:** purchases a second, latency, and for each issuer whether it is up, updated every 5 seconds.
- **Transactions:** search by RRN, STAN, the last 4 digits of the card, state, response code or time, and open one to see its trail.
- **Store-and-forward:** the reversals that still wait to be sent, and those that were set aside for a person.
- **Issuers:** each issuer with its latency, timeouts and outages of the last 24 hours.

### Take an issuer down

In a second terminal, in the same folder, connect to issuer B and type `silent` and Enter. It now reads and decides every purchase but
answers nothing:

```
docker compose attach --sig-proxy=false issuer-b
```

1. **Within 15 s,** send a purchase with `--bin 99000201`. After 10 s it gets `68`, and the switch has a reversal to send. The console
   lists it under Store-and-forward.
2. **Half a minute after `silent`,** the Overview shows ISSUER_B down, and the same command gets `91` at once. `--bin 99000101` still
   gets `00`.
3. **Type `up`** in the second terminal and wait about a minute. Purchases get `00` again, and the reversal has gone out. Ctrl+C leaves the
   terminal, and the issuer goes on.

Under Transactions, open the purchase that got `68`. Its trail shows what happened to it:

![A transaction in state REVERSED: forwarded to ISSUER_B, no answer after 10 seconds so decided 68, then the reversal advice confirmed](docs/images/console-transaction.png)

The Issuers screen keeps the outage:

![Both issuers up again, ISSUER_B with one outage of 1 minute 15 seconds in the last 24 hours](docs/images/console-issuers.png)

The same is in the journal:

```
docker compose exec postgres psql -U cardswitch -d cardswitch -c "select id, issuer_id, pan_masked, state, response_code from journal order by id"
```

```
 id | issuer_id |    pan_masked    |  state   | response_code
----+-----------+------------------+----------+---------------
  3 | ISSUER_B  | 990002******4442 | REVERSED | 68
  4 | ISSUER_B  | 990002******4442 | REFUSED  | 91
```

### Watch it

Send 100 purchases a second for half a minute:

```
docker compose run --rm acquirer-sim load --host switch --bin 99000101 --connections 8 --tps 100 --duration-s 30
```

- **Console:** <http://127.0.0.1:8080>, the Overview.
- **Grafana:** <http://127.0.0.1:3000>, user `admin`, password `GRAFANA_ADMIN_PASSWORD` in `.env`. The dashboard is the home page.
- **Prometheus:** <http://127.0.0.1:9090/alerts> has the four alerts.
- **Raw metrics:** <http://127.0.0.1:9464/metrics>

### Settle a day

At the end of a day, the switch writes what has to be paid: the purchases approved up to midnight UTC that were in no file yet, and
the reversals of purchases that an earlier file held. Only a day that has ended can be settled. Yesterday, in PowerShell:

```
$day = (Get-Date).ToUniversalTime().AddDays(-1).ToString("yyyy-MM-dd")
docker compose run --rm -v "${PWD}/settlements:/out" switch settle --date $day --out /out
```

In a shell on Linux it is `day=$(date -u -d yesterday +%F)`, and `run` needs `--user "$(id -u)"` and a `settlements` folder that you
made, so that the container may write there. The file is `settlements/settlement-<day>.csv`. Run it again and it is the same file.
[Section 48](docs/design.md#48-the-settlement-file) has the format.

### Stop it

`docker compose down` stops everything and keeps the data. `docker compose down -v` also deletes the data. Do that before you make a new
`.env`: the old database does not know the new password.

## How fast it is

**2,000 purchases a second with p99 under 50 ms and none refused,** on one AWS `c7a.2xlarge` (8 cores, 16 GB) that ran the load generator, the switch,
the issuer and PostgreSQL together. 20 ms of every answer is the simulated issuer. The time counts from when a request was due to be sent, so
a slow switch can't hide a queue.

| Requests/s | p99 ms, median | p99 ms, each run of 60 s            | Refused with `91`  |
| ---------- | -------------- | ----------------------------------- | ------------------ |
| **2,000**  | **38.5**       | 39.7, 44.5, 36.8, 36.6, 37.3, 42.6  | **0** of 720,000   |
| 2,250      | 40.1           | 40.1, 50.3, 30.2                    | 310 of 405,000     |
| 2,500      | 52.6           | 70.1, 93.2, 28.8, 53.0, 52.1, 27.5  | 1,500 of 900,000   |
| 3,000      | 46.3           | 45.7, 62.0, 31.8, 43.2, 46.9, 268.7 | 2,741 of 1,080,000 |

Half of the answers take about 24 ms or less, at every one of these rates.

Settings: 8 connections, 30 database connections, PostgreSQL 18.7 with its defaults (`fsync` and `synchronous_commit` on), a gp3 disk with 3,000 IOPS,
a new database and one minute of warm-up before each three runs.

What the figure does not say:

- **The minute of warm-up is not in it.** A cold switch at 2,000 requests/s refused 465 and 602 purchases in that minute.
- **Above 2,000 there are short stalls** in which purchases are refused. Their cause has not been found.
- **It was measured before migration `V8`,** which adds the indexes of the ops console. A payment writes about 40% more records to the
  database's log since then. A laptop run before and after is in [BENCHMARKS.md](BENCHMARKS.md); the AWS run was not repeated.
- It is one session on one machine, with runs of a minute. Hours, or a large journal, were not measured.

[BENCHMARKS.md](BENCHMARKS.md) has every run, the commands to repeat them, and how the first bottleneck was found: a pool of 10 database connections. Terraform for
the same machine is in [infra/](infra/), and [section 42](docs/design.md#42-one-ec2-instance-for-the-benchmark) says how to use it and what it costs.

## The code

Java 25 with virtual threads, plain sockets, plain JDBC and an ISO 8583 parser of its own, with no framework. Only the console's
API, a program of its own, uses Spring Boot. The console is React and TypeScript.

| Folder                         | Holds                                                                    |
| ------------------------------ | ------------------------------------------------------------------------ |
| [iso/](iso/)                   | ISO 8583 messages: fields, bitmaps, encoder and decoder                  |
| [switch/](switch/)             | The switch: connections, routing, journal, reversals, metrics            |
| [issuer-sim/](issuer-sim/)     | An issuer with cards and balances, which can be slow, silent or gone     |
| [acquirer-sim/](acquirer-sim/) | Sends purchases, one by one or as a load, and holds the end-to-end tests |
| [admin/](admin/)               | The console's read-only API, described in `openapi.yaml`                 |
| [console/](console/)           | The console in the browser, and its test against the whole system        |
| [monitoring/](monitoring/)     | Prometheus, the alerts and the Grafana dashboard                         |
| [infra/](infra/)               | Terraform for the benchmark machine                                      |

To build it and run all tests you need JDK 25, and Docker for the tests against a real PostgreSQL:

```
./gradlew build
```

Two of the tests play it all together. `ChaosTest` mixes lost answers, slow answers, copies and reversals at random, and `OutageTest` takes an
issuer down under load and brings it back. Both then check that each card has lost exactly what its purchases add up to.

The console needs Node 26 for its own tests:

```
cd console
npm ci
npm test
```

With everything started as above, a test in a real browser takes issuer B down, watches the console show it, and waits for the
reversal. It takes about two minutes:

```
npx playwright install chromium
npm run e2e
```

## Read more

[docs/design.md](docs/design.md) has every decision with its reason and what was turned down. Good places to start:

- [States of an authorization](docs/design.md#21-states-of-an-authorization)
- [Reversal advice and the SAF worker](docs/design.md#31-reversal-advice-and-the-saf-worker)
- [When an issuer is up, and what happens while it is down](docs/design.md#35-when-an-issuer-is-up-and-what-happens-while-it-is-down)
- [Scaling to 10 times the load](docs/design.md#43-scaling-to-10-times-the-load)
- [What went wrong](docs/design.md#44-what-went-wrong)

## What it does not do

- One switch for each database. Two are not supported yet ([section 43](docs/design.md#43-scaling-to-10-times-the-load) says why).
- No TLS and no authentication, also not on the console, so Compose opens its ports on this machine only.
- Purchases and full reversals only: no PIN, no chip data, no partial reversals, no clearing. The settlement file is written, not sent
  anywhere.

## Licence

[MIT](LICENSE)
