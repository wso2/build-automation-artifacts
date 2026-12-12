# Update Maven Build Job Configurations

A Jenkins Script Console Groovy script that **bulk-updates existing Maven Build Jenkins jobs** to add the configuration required for publishing to Nexus 3 and Maven Central. 

## What It Does

For each qualifying job (those that already have an `M2ReleaseBuildWrapper`), the script applies up to **8 configuration changes**:

| Step | Change | Details |
|---|---|---|
| 1 | **Credentials Binding** | Adds a `UsernamePassword` binding for credential ID `maven-central-token`, exposing `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` |
| 2 | **Config File Provider** | Binds the managed settings file `SETTINGS_FILE_ID` to the variable `CENTRAL_SETTINGS_XML` exactly once. If the variable is bound to another file ID, such as the `<file_id>` placeholder, that binding is switched to the right file, and any extra bindings for the variable are removed |
| 3 | **EnvInject** | Adds `CENTRAL_PUBLISHING_TYPE=USER_MANAGED` to the job's injected environment properties |
| 4 | **Release Goals** | Injects `-Dmaven.deploy.skip=true` inside the `-Darguments="..."` block of the M2 release goals to suppress the default Maven deploy during a release build. The rest of the goals are kept exactly, including `$` references such as `$GPG_PASSPHRASE`; an unquoted `-Darguments=...` value is quoted so it can hold the extra argument |
| 4b | **Nexus 3 Upload flag** | Enables the "Use Nexus3 Upload" boolean flag on the `M2ReleaseBuildWrapper` via reflection |
| 5 & 6 | **Post-build Steps** | Adds a Nexus upload step (`nexus-sh`) and `maven-central-sh` as `ScriptBuildStep` post-build steps, Nexus first, if not already present. An existing `nexus-sh-mi` step counts as the Nexus upload step, so MI jobs do not get a second one. A job with more than one Nexus upload step gets a warning |
| 7 | **Post-step run condition** | Sets the job's post-build steps to `RUN_POST_STEPS_IF` (default: **Run only if build succeeds**). Maven jobs default to running them regardless of the build result, which uploads and publishes a release whose build failed |

Each change is idempotent — already-configured jobs are left unchanged and logged as skipped.

### Safety checks

- **Settings file ID** — the script stops before touching any job if `SETTINGS_FILE_ID` is still the `<file_id>` placeholder, or if no managed config file has that ID (global or on any folder). The header shows where the file is stored.
- **Visibility** — a job can only use a managed file that is global or stored on one of its own folders. A job that cannot see the file is skipped and counted as an error, because binding it would leave a broken **please select** entry in the job's **Provide Configuration files** section.
- **Repairing earlier runs** — jobs from a run with the `<file_id>` placeholder still in place have a broken `CENTRAL_SETTINGS_XML` binding, sometimes next to a correct one. Re-running this script with the real `SETTINGS_FILE_ID` fixes them through step 2.

## Configuration

Edit the variables at the top of the script before running:

```groovy
def MODE             = "single"                          // "single" | "folder" | "list"
def SINGLE_JOB_NAME  = "test-jobs/maven-tester-support"  // full job path for single mode
def FOLDER_PATHS     = ["my-folder", "other-folder/sub"] // Jenkins folder paths for folder and list modes
def EXCLUDED_FOLDERS = ["iam-cloud"]                     // folders whose jobs must never be touched
def DRY_RUN          = true                              // true = report only, false = apply changes
def SETTINGS_FILE_ID = "<file_id>"                       // ID of the managed Maven settings.xml (required)
def RUN_POST_STEPS_IF = Result.SUCCESS                   // when post-build steps run (step 7)
```

`SETTINGS_FILE_ID` must be replaced with the ID of the managed Maven settings.xml that `maven-central.sh` uses. It is shown under **Manage Jenkins → Managed files**, or on a folder's **Config Files** page.

## Modes

| Mode | Behaviour |
|---|---|
| `single` | Updates one specific job identified by `SINGLE_JOB_NAME` |
| `folder` | Updates all qualifying jobs (with `M2ReleaseBuildWrapper`) found anywhere under each folder in `FOLDER_PATHS` |
| `list` | Diagnostic mode, no changes are made. Lists the jobs under each folder in `FOLDER_PATHS` (the jobs `folder` mode would process) with `[M2Release]` and `[excluded]` markers and per-folder counts, and flags any path that is not a folder, suggesting folders with a similar name. With `FOLDER_PATHS = []` it lists every job instead, then every folder that holds M2Release jobs, and ends with a `FOLDER_PATHS` block covering all of them (outermost folders only, `EXCLUDED_FOLDERS` left out) that you can paste into the script and trim. |

In `folder` mode:

- Each job is processed once, even when listed folders overlap. A folder listed inside another listed folder is reported as already included.
- If any path in `FOLDER_PATHS` is not a folder (a typo, wrong case, or a job path), the script stops before changing anything, so a folder is never silently left out.
- The header lists each folder with the number of jobs found under it, and warns about folders with no build jobs.

## Dry Run

Set `DRY_RUN = true` to preview all changes that _would_ be made without writing anything to Jenkins. The output clearly marks each change as pending. Set to `false` to apply.

## Required Jenkins Plugins

| Plugin | Used For |
|---|---|
| [M2 Release Plugin](https://plugins.jenkins.io/m2release/) | Detecting and modifying `M2ReleaseBuildWrapper` |
| [Credentials Binding Plugin](https://plugins.jenkins.io/credentials-binding/) | `SecretBuildWrapper` / `UsernamePasswordMultiBinding` |
| [Config File Provider Plugin](https://plugins.jenkins.io/config-file-provider/) | `ConfigFileBuildWrapper` / `ManagedFile` |
| [EnvInject Plugin](https://plugins.jenkins.io/envinject/) | `EnvInjectBuildWrapper` |
| [Managed Scripts Plugin](https://plugins.jenkins.io/managed-scripts/) | `ScriptBuildStep` (post-build steps) |

## Usage

1. Open Jenkins → **Manage Jenkins** → **Script Console**.
2. Paste the contents of `update-build-jobs.groovy`, and set `SETTINGS_FILE_ID`, `MODE` and `FOLDER_PATHS` / `SINGLE_JOB_NAME`. Run `MODE = "list"` first to check which jobs the folders hold, or with `FOLDER_PATHS = []` to find the folder paths.
3. Keep `DRY_RUN = true` and run to preview changes.
4. Review the output, then set `DRY_RUN = false` and run again to apply.

## Notes

- Jobs under `EXCLUDED_FOLDERS` are skipped by prefix match on the full job name.
- With `DRY_RUN = false`, each job's changes are saved together, once, after all steps succeed. If a step fails, nothing is saved for that job and it is reloaded from disk, so a job is never left half-updated. Fix the cause and re-run; jobs that are already done show ✅ and are not changed.
- The summary counts skipped jobs (no change needed, excluded, or not an M2 Release job) and errors (including jobs that cannot see the settings file) separately.
