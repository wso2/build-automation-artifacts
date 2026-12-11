# Publish to Nexus 3

A Bash script that uploads Maven release artifacts to a **Nexus 3 Repository** instance via its REST API. It is registered as a **Jenkins Managed Script** and executed as a post-build step inside a **Maven Build Project** that uses the **M2 Release Plugin**.

## How It Works

1. **Guard check** — exits silently if `IS_M2RELEASEBUILD` is not `true`.
2. **Repository selection** — if `CLOSE_NEXUS_STAGE=true` uploads to the `releases` repository; otherwise uploads to `staging`.
3. **Artifact discovery** — scans for release artifacts in the following locations (in priority order):
   - `artifacts/<artifactId>/<version>/` — custom artifacts directory used by `ReleaseEnvironment.java`
   - `target/checkout/` — Maven release checkout directory
   - `target/checkout/target/` — build output inside the checkout
   - `.repository/<group/path>/` — Maven local repository layout
4. **Artifact collection** — recursively collects all files, deriving Maven coordinates from `.pom` filenames (repository layout) or by parsing `pom.xml` files (project layout). Outputs one pipe-separated line per file: `groupId|artifactId|version|type|filepath`.
5. **Validation** — verifies every discovered component has at least a `.pom` and a main artifact (`.jar` or `.war`) before any upload is attempted.
6. **Release tag** — creates one Nexus tag for this build (see [Release Tags](#release-tags)), unless it already exists.
7. **Upload** — POSTs each unique `groupId:artifactId:version` component as a multipart form to the Nexus 3 Components REST API (`/service/rest/v1/components?repository=<repo>`), with the release tag attached (`maven2.tag`). Detects and surfaces Cloudflare security blocks if encountered.
8. **Summary** — prints the release tag. For staging uploads it also prints the `NEXUS_TAG` value to use with the [promotion pipeline](../manual-nexus-staging-promotion/README.md), but only when every component was uploaded with the tag.

## Requirements

- `bash` 4+, `curl`
- Network access to the Nexus instance. `maven.wso2.org` is behind Cloudflare. The deployer scripts and promotion pipelines identify themselves with `User-Agent: wso2-nexus-deployer`, and `nexus3.sh` reports it when Cloudflare blocks a request

## Environment Variables

### Required

| Variable | Description |
|---|---|
| `IS_M2RELEASEBUILD` | Must be `true` for the script to execute |
| `MVN_RELEASE_VERSION` | The release version being published (e.g. `1.2.3`) |

### Optional

| Variable | Default | Description |
|---|---|---|
| `NEXUS_URL` | `https://maven.wso2.org/nexus/` | Nexus base URL |
| `NEXUS_USER` | — | Nexus username (also read from `M2RELEASE_NEXUS_USER` or `MVNEXT_NEXUS_USER`) |
| `NEXUS_PASSWORD` | — | Nexus password (also read from `M2RELEASE_NEXUS_PASSWORD` or `MVNEXT_NEXUS_PASSWORD`) |
| `CLOSE_NEXUS_STAGE` | — | `true` → upload to `releases`; anything else → upload to `staging` |
| `NEXUS_API_PATH` | `service/rest/v1/components?repository=` | REST API path |
| `M2RELEASE_GROUP_ID` | — | Maven group ID of the project |
| `ARTIFACT_ID` / `M2RELEASE_ARTIFACT_ID` | — | Maven artifact ID (falls back to parsing `pom.xml`) |
| `NEXUS_RELEASE_TAG` | `<groupId>-<version>-<BUILD_TAG>` | Name of the Nexus tag attached to every uploaded component. Characters other than letters, digits, `_`, `-` and `.` are replaced with `-`. A name longer than 256 characters keeps its first 239 characters plus `-` and a 16-character hash of the full name, so long names stay distinct |
| `NEXUS_TAGGING` | `true` | Set to `false` to upload without a release tag |

## Release Tags

The Nexus `staging` repository is shared by every project, and different projects can release the same group ID and version (for example, connectors under `org.wso2.carbon.connector`). On its own, group ID plus version cannot tell one release build from another. To fix that, the script attaches a [Nexus tag](https://help.sonatype.com/en/tagging.html) to every component it uploads. With `NEXUS_TAG`, the promotion pipeline then moves the staged components carrying that tag, which is normally everything one release build uploaded.

- **Name** — `<groupId>-<version>-<BUILD_TAG>` by default, where Jenkins sets `BUILD_TAG` to `jenkins-<job>-<build number>`. For example: `org.wso2.carbon.identity.saml.common-999.0.15-jenkins-identity-saml-common-42`. Outside Jenkins, a UTC timestamp replaces `BUILD_TAG`. Set `NEXUS_RELEASE_TAG` to use your own name.
- **Attributes** — the tag records `groupId`, `version`, `repository` and, when Jenkins sets them, `jenkinsJob`, `jenkinsBuildNumber`, `jenkinsBuildUrl` and `gitCommit`. These are shown in the Nexus UI under **Browse → Tags**.
- **Log** — the tag name is printed at the start of the upload and again at the end (`Nexus release tag: ...`).
- **Promotion hint** — the `To promote this release, run the staging promotion pipeline with NEXUS_TAG=...` line appears only when every component was uploaded with the tag. If a component failed to upload or was uploaded untagged, the script warns instead, because promoting by tag would leave that component behind without any confirmation step.
- **Reuse** — a custom `NEXUS_RELEASE_TAG` that already exists is reused, so two builds given the same custom name share one tag, and promoting by it moves both. The default name includes the build number, so it is never reused.

Tagging never blocks a release:

- If the tag cannot be created, for example because the Nexus user lacks tag privileges, the script warns and uploads without a tag.
- If Nexus rejects an upload because of the tag, the script retries that component without it. At the end it lists the untagged components and shows the `tags/associate` call that tags them afterwards.

Tags are a Nexus Pro feature, like the staging API the promotion pipelines use. The Nexus user also needs privileges to read and create tags and to associate them with components (`nx-tags-*`).

## Artifact Discovery Locations

| Priority | Path | Notes |
|---|---|---|
| 1 | `artifacts/<artifactId>/<version>/` | Primary location set by `ReleaseEnvironment.java` |
| 2 | `target/checkout/` | Maven release plugin checkout directory |
| 3 | `target/checkout/target/` | Build output inside the checkout |
| 4 | `.repository/<group/path>/` | Maven local repository (all modules at the release version) |

## Validation Rules

Before any upload begins, every component is checked for:

- Presence of a `.pom` file
- Presence of at least one main artifact (`.jar` or `.war`)
- All listed files actually exist on disk

If validation fails, the script exits with an error and no uploads are performed.

## Jenkins Setup

### 1. Register as a Managed Script

The script must be stored in Jenkins as a **Managed Script** using the [Config File Provider](https://plugins.jenkins.io/config-file-provider/) plugin:

1. Go to **Manage Jenkins → Managed files → Add a new Config**.
2. Select type **Unix Shell Script**.
3. Set the **ID** to `nexus-sh`.
4. Paste the contents and save.

### 2. Required Jenkins Plugins

| Plugin | Purpose |
|---|---|
| [M2 Release Plugin](https://plugins.jenkins.io/m2release/) | Triggers release builds; sets `IS_M2RELEASEBUILD`, `MVN_RELEASE_VERSION`, `M2RELEASE_GROUP_ID` automatically |
| [Config File Provider](https://plugins.jenkins.io/config-file-provider/) | Stores and injects the managed script at build time |
| [Credentials Binding](https://plugins.jenkins.io/credentials-binding/) | Injects `NEXUS_USER` / `NEXUS_PASSWORD` from a stored credential |
| [Managed Scripts](https://plugins.jenkins.io/managed-scripts/) | Adds the managed script as a post-build step in the job UI |
| [EnvInject](https://plugins.jenkins.io/envinject/) | (Optional) Injects `CLOSE_NEXUS_STAGE` and other properties |

### 3. Configure the Maven Build Project

In the job configuration of your **Maven Build Project**:

#### Build Environment

- **✅ Inject passwords / credentials** *(Credentials Binding)*
  - Add a **Username and password (separated)** binding:
    - Credential: `nexus-deployer-credentials`
    - Username variable: `NEXUS_USER`
    - Password variable: `NEXUS_PASSWORD`

#### Post-build Actions

- **✅ Execute managed script** *(Managed Scripts)*
  - Script: `nexus-sh`

The M2 Release Plugin automatically exports the following variables that the script reads:

| Variable set by M2 Release Plugin | Description |
|---|---|
| `IS_M2RELEASEBUILD` | Set to `true` during a release build (script exits silently otherwise) |
| `MVN_RELEASE_VERSION` | The version being released |
| `M2RELEASE_GROUP_ID` | The Maven group ID of the project |

### 4. Stored Credentials

Create the following credential in **Manage Jenkins → Credentials**:

| ID | Type | Description |
|---|---|---|
| `nexus-deployer-credentials` | Username/Password | Nexus user with write access to the target repository and tag privileges (see [Release Tags](#release-tags)) |

### 5. Bulk Job Update

To apply this configuration across many existing jobs at once, use the `update-build-jobs.groovy` script from the `update-build-jobs/` directory via the Jenkins Script Console.
