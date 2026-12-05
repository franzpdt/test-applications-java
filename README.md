# test-applications-java / project-api

A Spring Boot REST API for testing and observability purposes. Provides project management endpoints, a CPU stress endpoint, and a memory stress endpoint that triggers an `OutOfMemoryError`.

## Requirements

- OpenJDK 21+
- Gradle (or use the bundled `./gradlew` / `gradlew.bat` wrapper)

Run `install-dependencies.sh` on a fresh Ubuntu machine to install OpenJDK 21 automatically.
On Windows, run `install-dependencies.ps1` as Administrator (requires `winget`).

## Endpoints

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/projects` | List all projects (5 seeded on startup) |
| GET | `/api/projects/{id}` | Get project by ID |
| GET | `/api/stress/cpu?duration=60` | Saturate all CPU cores for `duration` seconds (1–300, default 60) |
| GET | `/api/stress/memory` | Allocate memory in 10 MB chunks until `OutOfMemoryError` |
| GET | `/api/metadata/virtual-file` | Returns content of the Dynatrace OneAgent virtual enrichment file (indirection resolved). 404 if OneAgent is not installed. |
| GET | `/api/wif/call?case=ok&alg=ES384` | Lambda only, and only when `WIF_TARGET_URL` and `WIF_AUDIENCES` are set (404 otherwise): gets an AWS web identity token, calls `<WIF_TARGET_URL>/api/wif/whoami` with it and returns what happened. Cases: `ok`, `none`, `tampered`, `expired`, `wrong-aud`, `long-duration`, `wrong-tag` (see below) |
| GET | `/api/wif/whoami` | Only when `WIF_ISSUER` is set (404 otherwise): validates the `Authorization: Bearer` token (AWS web identity token: signature against the pinned issuer's keys, issuer, audience, expiry, lifetime, account, function ARN, tenant/app tags). **Every check always runs**; the answer lists all 17 results (`pass`, `fail`, `skipped`, `not_evaluated`) and the identity. 200, 401 (rejected: `reason` = first failed check, `failed` = all failed checks), 503 (issuer keys unavailable and nothing else failed) |


## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `APP_PORT` | `5000` | HTTP listen port |
| `APP_LOG_PATH` | `./logs` | Directory for log files |
| `WIF_LOG_SIGNATURE_CHARS` | `full` | How much of an AWS web identity token's signature the `wif` logger writes: `full` (whole token) or a number of characters (see below) |
| `WIF_TARGET_URL` | – | Lambda route `/api/wif/call`: base URL of the service that validates the token (required for the route) |
| `WIF_AUDIENCES` | – | comma-separated audiences of the token, 1–10 (required for the route) |
| `WIF_DURATION` | `120` | token lifetime in seconds, 60–3600 |
| `WIF_REQUEST_TAGS` | – | `k=v,k=v`, become the `request_tags` claim |
| `WIF_ALG` | `ES384` | `ES384` or `RS256` (the `alg` query parameter overrides it) |
| `WIF_ISSUER` | – | `/api/wif/whoami`: the trusted issuer URL, pinned (`https`, `http` only for localhost). Activates the endpoint |
| `WIF_AUDIENCE` | – | audience the token must contain (required with `WIF_ISSUER`) |
| `WIF_EXPECTED_ACCOUNT`, `WIF_EXPECTED_FUNCTION_ARN` | – | required `aws_account` / `lambda_source_function_arn` claims (check skipped if unset) |
| `WIF_EXPECTED_TENANT`, `WIF_EXPECTED_APP` | – | required `tenant` / `app`, as principal tag and as request tag (skipped if unset) |
| `WIF_MAX_LIFETIME_SECONDS` | `120` | longest accepted token lifetime (`exp - iat`) |
| `WIF_CLOCK_SKEW_SECONDS` | `0` | tolerance for `exp` |
| `WIF_IAT_TOLERANCE_SECONDS` | `5` | how far in the future `iat` may lie |

## AWS outbound identity federation (WIF), work in progress

The package `com.example.projectapi.wif` gets short-lived, signed JWTs from AWS STS (`GetWebIdentityToken`)
without the AWS SDK:

- `SigV4Signer`: AWS Signature Version 4 request signing (JDK only).
- `StsWebIdentityClient`: sends the signed Query API request to the regional STS endpoint and parses the XML
  response (token, expiration, or the STS error). Takes 1–10 audiences, a lifetime, `ES384` or `RS256`, and tags.
- `WifLog`: one structured log line per stage, with the field `wif.stage`: `sts.request` (signed request,
  SigV4 canonical request, string to sign) and `sts.response` (status, headers, body, decoded token header and
  claims). The session token, access key ID and request signature are always redacted. The token itself is
  logged in full by default; `WIF_LOG_SIGNATURE_CHARS=<n>` keeps only the first n characters of its signature.
  A complete logged token can be replayed until it expires.

`WifCaller` and the Lambda route `/api/wif/call` use it: the route gets a token, sends it to `WIF_TARGET_URL` as
`Authorization: Bearer` and reports the answer (stages `ec2.request` and `ec2.response` are logged too). `case` changes one
thing so the target's validation can be seen to accept and reject: `ok`, `none` (no header), `tampered` (signature
changed), `expired` (sent after it expired, waits about 65 s), `wrong-aud`, `long-duration`, `wrong-tag` (AWS refuses
these if the role's policy pins audiences, lifetime and tags). The VM side is `/api/wif/whoami`: `WifValidator` checks the token with the JDK's own
signature support (no Spring Security, no JWT library) against the keys of the pinned issuer (`HttpJwksSource`: discovery
document and key set, cached by `max-age`, fail closed) and logs every check (`ec2.received`, `ec2.jwks`, `ec2.check`,
`ec2.decision`). `ec2.decision` carries the complete token (always, whatever `WIF_LOG_SIGNATURE_CHARS` says, which applies to the
Lambda side only), its decoded header and claims and all check results. The `wif` logger also writes JSON lines to `${APP_LOG_PATH}/wif.log`. Unit tests: `cd project-api && ./gradlew test`. Live checks against real STS (need an
AWS account with outbound identity federation enabled and credentials in the environment) are skipped unless
`WIF_LIVE_TEST=true`; `WifCallerLiveTest` runs the whole route flow against a local stand-in target:

```bash
eval "$(aws configure export-credentials --format env)"
AWS_REGION=us-east-1 WIF_LIVE_TEST=true ./gradlew test --tests '*StsWebIdentityClientTest.liveCall' --rerun-tasks
```

## Running locally (standalone)

**Linux / macOS:**
```bash
./start.sh
APP_PORT=8080 APP_LOG_PATH=/var/log/project-api ./start.sh
```

**Windows (PowerShell):**
```powershell
.\start.ps1
$env:APP_PORT=8080; $env:APP_LOG_PATH="C:\logs\project-api"; .\start.ps1
```

Builds the fat jar and starts the API on port 5000.

## Calling the API

**Linux / macOS:**
```bash
./call-apis.sh                          # targets http://localhost:5000
./call-apis.sh http://my-host:5000      # custom base URL
```

**Windows (PowerShell):**
```powershell
.\call-apis.ps1                         # targets http://localhost:5000
.\call-apis.ps1 http://my-host:5000     # custom base URL
```

Runs in an infinite loop, exercising all endpoints in a 7-minute cycle.

## Build

Build the Spring Boot fat jar locally (writes to `project-api/build/libs/`):

```bash
./build.sh
```

## Docker

Build local API + caller images (auto-detects `podman` or `docker`):

```bash
./build-local-image.sh             # add --no-cache to skip the layer cache
./push-local.sh                    # tag and push to localhost:32000
```

Run the API container:

```bash
docker run -p 5000:5000 <DOCKER_REGISTRY>/project-api:latest
```

Run API + caller together with compose:

```bash
docker run -d --name project-api -p 5000:5000 <DOCKER_REGISTRY>/project-api:latest
docker run -d --name project-api-caller \
  -e BASE_URL=http://project-api:5000 \
  --link project-api \
  <DOCKER_REGISTRY>/project-api-caller:latest
```

## Systemd (Linux service)

Install the API as a systemd service (builds the jar, creates a dedicated service user, and registers the unit):

```bash
sudo ./deploy-service.sh
```

Install the API caller as a separate systemd service. Optionally pass a custom base URL:

```bash
sudo ./deploy-api-caller.sh                        # defaults to http://localhost:5000
sudo ./deploy-api-caller.sh http://other-host:5000
```

Extra environment variables can be injected into the API service by adding `Environment=KEY=VALUE` lines to `service.environment.variables.txt` before running `deploy-service.sh`.

```
sudo systemctl status project-api
sudo systemctl status project-api-caller
sudo journalctl -u project-api -f
```

## Windows service

Install the API as a Windows scheduled task (builds the jar and registers it):

```powershell
# Run as Administrator
.\deploy-service.ps1
```

Install the API caller as a separate Windows service:

```powershell
# Run as Administrator
.\deploy-api-caller.ps1                        # defaults to http://localhost:5000
.\deploy-api-caller.ps1 http://other-host:5000
```

Extra environment variables can be injected by adding `KEY=VALUE` lines to `service.environment.variables.txt` before running `deploy-service.ps1`.

```powershell
Get-ScheduledTask project-api
Stop-ScheduledTask project-api; Start-ScheduledTask project-api
Get-Content "C:\ProgramData\project-api\logs\project-api.log" -Wait
```

## Restarting (auto-detect)

Both `restart.sh` (Linux/macOS) and `restart.ps1` (Windows) auto-detect the running mode (k8s / service / docker / podman / process) and restart accordingly:

```bash
./restart.sh                 # Linux/macOS
./restart.sh -n my-namespace # k8s: specific namespace
```

```powershell
.\restart.ps1                      # Windows
.\restart.ps1 -Namespace my-ns     # k8s: specific namespace
```

## Kubernetes

```bash
# Replace <DOCKER_REGISTRY> placeholders in deployment.yaml first
kubectl apply -f deployment.yaml
```

Deploys `project-api` (ClusterIP on port 80 → container 5000) and `project-api-caller` (connects via Kubernetes DNS `http://project-api`).

## Development

```bash
cd project-api

# Run tests
./gradlew test

# Run a single test class
./gradlew test --tests "com.example.projectapi.SomeTest"

# Build fat jar
./gradlew bootJar

# Run with dev profile (verbose logging)
SPRING_PROFILES_ACTIVE=dev ./gradlew bootRun
```
