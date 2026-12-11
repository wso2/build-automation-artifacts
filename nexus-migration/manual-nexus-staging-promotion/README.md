# Promote Staging to Releases and Maven Central

A Jenkins Declarative Pipeline that promotes Maven artifacts from a Nexus 'staging' repository to Nexus 'releases' repository and **Central Publisher Portal**. This pipeline is used for artifacts that were already published to Nexus 'staging' and need to be propagated to Nexus 'releases' and Central Publisher Portal manually.

## Workflow

```
Nexus Staging  ──(download)──▶  Jenkins Agent  ──(move)──▶  Nexus Releases
                                      │
                                      └──(maven-central.sh)──▶  Maven Central or Central Publisher Portal
```

1. **Validate Parameters** — requires either `NEXUS_TAG`, or `GROUP_ID` and `VERSION` (`ARTIFACT_ID` is optional; omit it to promote all artifacts under the group and version). See [Choosing What to Promote](#choosing-what-to-promote).
2. **Find Components in Staging** — searches the Nexus staging repository with the component search API (`/service/rest/v1/search`), by tag or by group and version. Only components that match the parameters exactly are kept. The keyword search used with `GROUP_ID_EXACT=false` is narrowed to `GROUP_ID` and its sub-groups. It then lists every selected component with its release tags, and warns when they come from more than one release build or have no tag. When all listed components share one tag, it says whether `NEXUS_TAG` with that tag would select the same components or more.
3. **Confirm Promotion** — only when selecting by group and version: the pipeline pauses (up to 30 minutes) until someone reviews the list and clicks **Promote**. Selecting by `NEXUS_TAG` skips this step.
4. **Download Artifacts from Nexus** — downloads the selected components' artifacts (excluding hash files) into Maven local repository layout at `.repository/<group/path>/<artifactId>/<version>/`. Hash files are intentionally skipped as `maven-central.sh` regenerates them.
5. **Move Staging → Releases** — calls the Nexus staging move API (`/service/rest/v1/staging/move/<releases-repo>`) once per component found in step 2 (`group` + `name` + `version`, plus `tag` when using `NEXUS_TAG`). Only those components move. Others that share the group and version, or that gained the tag after step 2, stay in staging. If a move fails, the components already moved are moved back to staging and the pipeline fails, so a re-run starts from a clean selection. If moving them back also fails, the log lists them and the call that moves them back. This is done **after** downloading so artifacts are safely local first.
6. **Publish to Maven Central** — runs `maven-central.sh` (provided as a Jenkins managed config file) once per selected group and version to bundle, sign, upload, and validate the artifacts on Maven Central. `maven-central.sh` bundles a group's sub-groups with it, so a sub-group is skipped when its parent group was already published at the same version. Groups not under a [registered namespace](../maven-central-publish/README.md#registered-namespaces) are skipped by the script (they stay in Nexus releases) without failing the pipeline.
7. **Cleanup** — removes the downloaded `.repository` directory and the `.promotion` selection files from the workspace regardless of outcome.

## Choosing What to Promote

Every project shares the Nexus `staging` repository, and different projects can stage the same group ID and version, for example connectors under `org.wso2.carbon.connector`. So group ID plus version does not always identify a single release.

| Selection | When to use | What moves |
|---|---|---|
| `NEXUS_TAG=<tag>` (recommended) | The release was uploaded by a `nexus3.sh` that tags uploads. The tag is printed at the end of the release build log: `Nexus release tag: ...` | The staged components carrying the tag. Normally that is everything the release build uploaded. No confirmation needed |
| `GROUP_ID` + `VERSION` (+ `ARTIFACT_ID`) | Artifacts staged before tagging was enabled, or when the tag is unknown | The listed components, after you confirm. The list shows each component's tags, so components from another release build stand out |

A tag selects by membership, so check the release build log before promoting by tag:

- **Untagged or missing components** — if the log warns that some components failed to upload or were uploaded without the tag, the tag does not cover them. In that case it does not print the `NEXUS_TAG=...` hint. Tag them as the log describes, or promote by `GROUP_ID` + `VERSION` and review the list.
- **Reused custom tags** — if two builds used the same custom `NEXUS_RELEASE_TAG`, the tag covers both builds' components.

For a multi-module project, leave `ARTIFACT_ID` blank. Setting it promotes only that one artifact, for example only the parent POM.

## Parameters

| Parameter | Default | Description |
|---|---|---|
| `NEXUS_TAG` | — | Release tag printed by `nexus3.sh` in the release build log. When set, the staged components carrying this tag are promoted, and `GROUP_ID`, `ARTIFACT_ID`, `VERSION` and `GROUP_ID_EXACT` are ignored. See [Choosing What to Promote](#choosing-what-to-promote) |
| `GROUP_ID` | — | Maven group ID of the artifact (e.g. `com.wso2.test`). Required unless `NEXUS_TAG` is set |
| `ARTIFACT_ID` | — | Maven artifact ID (e.g. `mytest`). Leave blank to promote **all** artifacts under `GROUP_ID` + `VERSION` |
| `VERSION` | — | Release version to promote (e.g. `1.0.0`). Required unless `NEXUS_TAG` is set |
| `GROUP_ID_EXACT` | `true` | `true`: match `GROUP_ID` exactly; `false`: also match its sub-groups (e.g. `org.wso2.carbon.identity.*`) |
| `CENTRAL_PUBLISHING_TYPE` | `USER_MANAGED` | `USER_MANAGED`: validate only, manual publish via portal; `AUTOMATIC`: auto-publish immediately |
| `NEXUS_URL` | `https://maven.wso2.org/nexus` | Nexus base URL (no trailing slash) |
| `NEXUS_STAGING_REPO` | `staging` | Source repository in Nexus |
| `NEXUS_RELEASES_REPO` | `releases` | Target repository in Nexus |

## Required Jenkins Credentials

Create the following credentials in **Manage Jenkins → Credentials**:

| Credential ID | Type | Used For |
|---|---|---|
| `nexus-deployer-credentials` | Username/Password | Nexus REST API authentication (`NEXUS_USER` / `NEXUS_PASSWORD`) |
| `maven-central-token` | Username/Password | Central Publisher Portal token (`CENTRAL_TOKEN_USERNAME` / `CENTRAL_TOKEN_PASSWORD`) |

## Required Managed Config Files

Create the following managed files in **Manage Jenkins → Managed files** using the [Config File Provider](https://plugins.jenkins.io/config-file-provider/) plugin:

| File ID | Type | Used For |
|---|---|---|
| `file_id` | Maven settings.xml | Injected as `CENTRAL_SETTINGS_XML`; contains `gpg.homedir`, `gpg.passphrase`, and Central server credentials |
| `maven-central-sh` | Unix Shell Script | The `maven-central.sh` script, written to a temp path and executed via `bash "$MAVEN_CENTRAL_SCRIPT"` |

## Agent

Runs on a Jenkins agent with label `TEST_PRODUCT_FOCAL_ECS`. Update this label to match your environment.

## Environment Variables Set for `maven-central.sh`

| Variable | Value |
|---|---|
| `IS_M2RELEASEBUILD` | `true` |
| `CLOSE_NEXUS_STAGE` | `true` |
| `MVN_RELEASE_VERSION` | Version of the selected group being published (set per run) |
| `M2RELEASE_GROUP_ID` | Actual group of the selected components (set per run, one run per group and version) |
| `ARTIFACT_ID` | `params.ARTIFACT_ID` |
| `CENTRAL_PUBLISHING_TYPE` | `params.CENTRAL_PUBLISHING_TYPE` |
| `CENTRAL_SKIPPED_GROUPS_FILE` | `$WORKSPACE/.central-skipped-groups` (the script records groups skipped for not having a registered namespace; used for the summary) |

## Post-Build Behaviour

| Outcome | `USER_MANAGED` | `AUTOMATIC` |
|---|---|---|
| **Success** | Prints a reminder to visit [central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments) to publish or drop | Confirms artifacts were published |
| **Success, some groups skipped** | Lists the groups waiting on the Portal and, separately, the groups not published because their namespace is not registered | Lists the published groups and, separately, the skipped groups |
| **Aborted** (e.g. **Promote** not clicked) | Logs that nothing was moved if it stopped before the move | Same |
| **Failure** | Logs a failure message | Logs a failure message |
| **Always** | Removes `.repository` and `.promotion` directories from workspace | Same |
