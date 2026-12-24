# Azure VM hand-off

For the person setting up the production VM. The stack is Docker Compose: `app` (Spring Boot),
`postgres` (16), `redis` (7) and `caddy` (auto HTTPS). Only Caddy publishes ports. Files:
`deploy/docker-compose.prod.yml`, `deploy/Caddyfile`, `deploy/backup.sh`,
`.github/workflows/deploy.yml`, `.env.example`.

## 1. Prerequisites

- An Ubuntu LTS VM with **4 GB RAM** (see §9 on memory) and a public IP.
- **DNS label.** On the VM's public IP resource, go to Configuration → DNS name label. That gives
  `<label>.<region>.cloudapp.azure.com`, which becomes `APP_DOMAIN`.
- **NSG inbound rules:** allow **80/tcp** and **443/tcp** from Any. Caddy needs 80 for the
  Let's Encrypt challenge and the HTTP→HTTPS redirect. **Keep 22/tcp closed:** deploys and admin
  commands go through Azure's run-command (ADR 0009), not SSH.
- **Server setup.** `deploy/server-setup.sh` does the rest of this section on a fresh Ubuntu 24.04
  VM, plus updates, swap, ufw, fail2ban and the backup cron. Run it as the admin user
  (e.g. `azureuser`), who then owns `/opt/tomato`. By hand instead:
- **Docker Engine + the compose plugin**, and git:
  ```bash
  curl -fsSL https://get.docker.com | sudo sh   # or follow docs.docker.com/engine/install/ubuntu
  sudo apt-get install -y git
  docker compose version                        # must print v2.x
  ```
- **A deploy user in the docker group** that owns `/opt/tomato`:
  ```bash
  sudo adduser --disabled-password --gecos "" deploy
  sudo usermod -aG docker deploy
  sudo mkdir -p /opt/tomato && sudo chown deploy:deploy /opt/tomato
  ```

## 2. Clone

```bash
sudo -iu deploy
git clone https://github.com/<owner>/<repo>.git /opt/tomato
```
Cloning is optional and only for a manual run. The deploy workflow does not use git on the VM: it
sends `deploy/`, `scripts/` and `.env.example` along with each deploy, and the VM pulls a
ready-built image, so it needs no repository credentials. Only `.env` must exist first.

## 3. Create `/opt/tomato/.env`

```bash
cd /opt/tomato && cp .env.example .env && chmod 600 .env
```
Write plain `KEY=value` lines without quotes, and never `source` the file: it is Docker's format,
not shell. `.env` is git-ignored and Docker-ignored, so never commit it. Set every variable:

| Variable | Value | How to generate / notes |
|---|---|---|
| `APP_DOMAIN` | `<label>.<region>.cloudapp.azure.com` | The DNS label from §1. Required. |
| `POSTGRES_DB` | `tomato` | |
| `POSTGRES_USER` | `tomato` | |
| `POSTGRES_PASSWORD` | random | `openssl rand -hex 24`. Required. Applied only when the `pgdata` volume is first created; changing it later needs `ALTER USER`. |
| `JWT_SECRET` | random, ≥ 32 bytes | `openssl rand -hex 32`. Required. The app refuses to start if it is shorter or still contains `change-me`. |
| `ADMIN_EMAIL` | optional | Bootstrap admin, created once at startup if both admin fields are set. |
| `ADMIN_PASSWORD` | optional | `openssl rand -hex 16`. Must not contain `change-me`. |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | **Exactly this value.** The graders sign webhooks with it. Required. |
| `PAYMENT_REJECT_REPLAYS` | `true` | Replays get 409 `DUPLICATE_EVENT`; `false` returns 200 `duplicate: true` (ADR 0004). |
| `EVAL_ENABLED` | `true` | Turns on `POST /api/eval/actors`, which the graders need on the live link. |
| `AZURE_OPENAI_ENDPOINT` | optional | From the Azure OpenAI resource, e.g. `https://<name>.openai.azure.com`. |
| `AZURE_OPENAI_API_KEY` | optional | Key 1 of that resource. |
| `AZURE_OPENAI_DEPLOYMENT` | optional | Your model deployment name. If any of the AI values are empty, support uses its deterministic fallback. |
| `AZURE_OPENAI_API_VERSION` | `2024-10-21` | |
| `LLM_BASE_URL` | optional | Any OpenAI-compatible endpoint; takes priority over the Azure values when all three `LLM_*` are set. Gemini: `https://generativelanguage.googleapis.com/v1beta/openai`. |
| `LLM_API_KEY` | optional | For Gemini, a free key from Google AI Studio. |
| `LLM_MODEL` | optional | e.g. `gemini-3.5-flash-lite`. |
| `SPRING_PROFILES_ACTIVE` | `prod` | `prod,spike` turns on the `/spike/*` checks (§8). |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError` | See §9. |

The compose file passes only these variables to the app. Other settings in
`application.yml` (e.g. `PAYMENT_WEBHOOK_TOLERANCE_SECONDS`, `DB_POOL_SIZE`, `CITY_SPEED_KMH`)
keep their defaults unless you also add them to `deploy/docker-compose.prod.yml`.

## 4. First start

```bash
cd /opt/tomato
alias dc='docker compose -f deploy/docker-compose.prod.yml --env-file .env'
dc up -d --build        # first build downloads Maven dependencies: a few minutes
dc ps                   # app should become "healthy"
dc logs -f app caddy    # Caddy logs the certificate it obtains for APP_DOMAIN
```
Caddy obtains the TLS certificate by itself once `APP_DOMAIN` resolves to the VM and ports 80
and 443 are open. Flyway creates the schema on the app's first start.

## 5. GitHub Actions deploy

`.github/workflows/deploy.yml` runs after **CI** succeeds on `main`, or by hand with
"Run workflow". It builds the image on GitHub's runner, pushes it to this repository's GHCR
package, signs in to Azure and runs `deploy/remote-deploy.sh` inside the VM. That script pulls
the image, runs `up -d --no-build`, waits up to 2 minutes for `/actuator/health` to report UP and
restarts Caddy. If the new version never becomes healthy, it starts the previous one again and the
run fails with "rolled back to ...". The runner then runs `scripts/warmup.sh` against the public
URL. Until the `AZURE_CLIENT_ID` variable is set the job is skipped.

To freeze the live site (for example after submitting), set the repository variable `AUTO_DEPLOY`
to `off`. Pushes to `main` then stop deploying; "Run workflow" still does.

There is no stored key. Azure trusts GitHub's own short-lived token for this repository's `main`
branch (ADR 0009). Set it up once in Azure Cloud Shell (Bash):
```bash
SUB=$(az account show --query id -o tsv)
VM=$(az vm show -g rg-tomato -n vm-tomato --query id -o tsv)
APP=$(az ad app create --display-name tomato-live-deploy --query appId -o tsv)
az ad sp create --id "$APP"
# repositories created since 15 July 2026 use this subject format, with owner and repository ids
az ad app federated-credential create --id "$APP" --parameters '{"name":"github-main",
  "issuer":"https://token.actions.githubusercontent.com","audiences":["api://AzureADTokenExchange"],
  "subject":"repo:<owner>@<owner-id>/<repo>@<repo-id>:ref:refs/heads/main"}'
az role definition create --role-definition '{"Name":"Tomato VM deployer","AssignableScopes":["/subscriptions/'$SUB'"],
  "Actions":["Microsoft.Compute/virtualMachines/read","Microsoft.Compute/virtualMachines/runCommand/action"]}'
az role assignment create --assignee "$APP" --role "Tomato VM deployer" --scope "$VM"
```
Then add three repository **variables** (Settings → Secrets and variables → Actions → Variables).
They are identifiers, not secrets: `AZURE_CLIENT_ID` (`$APP`), `AZURE_TENANT_ID`
(`az account show --query tenantId`) and `AZURE_SUBSCRIPTION_ID` (`$SUB`).

To run a command on the VM yourself, use Cloud Shell:
```bash
az vm run-command invoke -g rg-tomato -n vm-tomato --command-id RunShellScript \
  --scripts 'docker ps' --query 'value[0].message' -o tsv
```

## 6. Nightly backups

```bash
mkdir -p /opt/tomato/backups     # the cron redirect below needs it to exist
crontab -e                       # as deploy, add:
30 21 * * * /opt/tomato/deploy/backup.sh >> /opt/tomato/backups/backup.log 2>&1
```
The VM clock is UTC, so 21:30 is 03:00 IST. `backup.sh` writes a gzipped `pg_dump` and keeps the newest 7. Run it once by hand to test it.
To restore into an **empty** database:
```bash
gunzip -c backups/tomato-<stamp>.sql.gz | dc exec -T postgres psql -U tomato -d tomato
```
The backups sit on the same disk as the database. Copy them off the VM (e.g. to Blob Storage)
if you need real disaster recovery.

## 7. Uptime monitoring

Create an UptimeRobot HTTP(S) monitor on `https://<APP_DOMAIN>/actuator/health` (5-minute interval).
The health check includes Postgres and Redis, so it returns 503 DOWN if either is down.
The live link must stay up until 31 Jan.

## 8. Verify

```bash
D=https://<APP_DOMAIN>
curl -fsS $D/actuator/health                                    # {"status":"UP",...}
curl -fsSL -o /dev/null -w '%{http_code}\n' $D/docs             # 200 (Swagger UI)
curl -fsS $D/v3/api-docs | head -c 200                          # OpenAPI JSON
curl -s -X POST $D/api/payments/webhook -H 'Content-Type: application/json' -d '{}'
                                                                # 401 INVALID_SIGNATURE
curl -fsS -X POST $D/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
                                                                # ids + tokens (creates test rows)
```

**Spike checks.** These prove that Postgres, Redis GEO and SSE through Caddy work on this VM.
Set `SPRING_PROFILES_ACTIVE=prod,spike` in `.env`, then run `dc up -d` (this recreates the app), then:
```bash
curl -fsS $D/spike/db       # Postgres version + now()
curl -fsS $D/spike/redis    # GEOSEARCH result with distances
curl -N   $D/spike/sse      # one "tick" event every 5 s for 60 s
```
If the ticks arrive in bursts instead of every 5 s, something is buffering: check that the
Caddyfile still has `flush_interval -1` and no `encode`. Afterwards set the profile back to
`prod` and run `dc up -d`. The spike profile also logs a line every 2 s.

## 9. Memory on a 4 GB VM

- Compose sets no memory limit on the app container, so `MaxRAMPercentage=50` sizes the heap
  against the VM's RAM: up to ~2 GB, plus a few hundred MB outside the heap. Postgres on its
  defaults, Redis (a few hundred bytes per rider) and Caddy together need a few hundred MB more.
- CI builds the image, so a deploy only loads it and restarts the container. A manual
  `up -d --build` on the VM runs the Maven build there and is the memory peak; add 2 GB of swap:
  ```bash
  sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
  ```
- If the kernel still kills processes for lack of memory, lower `JAVA_OPTS` to
  `-XX:MaxRAMPercentage=40` and watch `docker stats`. On a heap OOM,
  `-XX:+ExitOnOutOfMemoryError` makes the JVM exit and `restart: unless-stopped` brings it back.
- Container logs are capped by compose (app 5 × 20 MB, others 3 × 10 MB).
