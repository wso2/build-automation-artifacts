# Update Maven Build Job Configurations

A Jenkins Script Console Groovy script that **bulk-updates existing Maven Build Jenkins jobs** to add the configuration required for publishing to Nexus 3 and Maven Central. 

## What It Does

For each qualifying job (an enabled job that already has an `M2ReleaseBuildWrapper`), the script applies up to **9 configuration changes**:

| Step | Change | Details |
|---|---|---|
| 1 | **Credentials Binding** | Adds a `UsernamePassword` binding for credential ID `maven-central-token`, exposing `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` |
| 2 | **Config File Provider** | Binds the managed settings file `SETTINGS_FILE_ID` to the variable `CENTRAL_SETTINGS_XML` exactly once. If the variable is bound to another file ID, such as the `<file_id>` placeholder, that binding is switched to the right file, and any extra bindings for the variable are removed |
| 3 | **EnvInject** | Adds `CENTRAL_PUBLISHING_TYPE=USER_MANAGED` to the job's injected environment properties |
| 4 | **Release Goals** | Injects `-Dmaven.deploy.skip=true` inside the `-Darguments="..."` block of the M2 release goals to suppress the default Maven deploy during a release build. The goals are read the way Jenkins splits them into arguments, so a quoted option such as `"-Darguments=-Dx=one"` counts too. The rest of the goals are kept exactly, including `$` references such as `$GPG_PASSPHRASE`; a plain `-Darguments=...` value is quoted so it can hold the extra argument. The result is checked before it is used: if it would not split into the intended arguments, the job is reported as an error and not changed |
| 4b | **Nexus 3 Upload flag** | Enables the "Use Nexus3 Upload" boolean flag on the `M2ReleaseBuildWrapper` via reflection |
| 5 & 6 | **Post-build Steps** | Adds a Nexus upload step (`nexus-sh`) and `maven-central-sh` as `ScriptBuildStep` post-build steps, Nexus first, if not already present. An existing `nexus-sh-mi` step counts as the Nexus upload step, so MI jobs do not get a second one. A job with more than one Nexus upload step gets a warning |
| 7 | **Post-step run condition** | Sets the job's post-build steps to `RUN_POST_STEPS_IF` (default: **Run only if build succeeds**). Maven jobs default to running them regardless of the build result, which uploads and publishes a release whose build failed |
| 8 | **Snapshot repository URL** | In **Deploy artifacts to Maven repository**, changes a repository URL in `OLD_SNAPSHOT_REPO_URLS` to exactly `NEW_SNAPSHOT_REPO_URL`, the Nexus 3 snapshots repository `https://maven.wso2.org/nexus/repository/snapshots/`. The old URLs are the Nexus 2 snapshots URL (over `https://` or `http://`) and `https://maven.wso2.org/nexus/repositories/snapshots/`, a wrong path an earlier version of the script set (deploys to it fail with `400 Bad Request`), so a rerun corrects those jobs. A trailing `/` is ignored when matching. The repository ID and other settings are kept. Other URLs, such as `releases` ones (handled separately), are left alone |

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
def SKIP_DISABLED_JOBS = true                            // only enabled jobs are updated
def DRY_RUN          = true                              // true = report only, false = apply changes
def SETTINGS_FILE_ID = "<file_id>"                       // ID of the managed Maven settings.xml (required)
def RUN_POST_STEPS_IF = Result.SUCCESS                   // when post-build steps run (step 7)
def OLD_SNAPSHOT_REPO_URLS = [                            // step 8: from
    "https://maven.wso2.org/nexus/content/repositories/snapshots/",
    "http://maven.wso2.org/nexus/content/repositories/snapshots/",
    "https://maven.wso2.org/nexus/repositories/snapshots/",      // wrong path set by an earlier version
]
def NEW_SNAPSHOT_REPO_URL = "https://maven.wso2.org/nexus/repository/snapshots/"   // step 8: to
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
- Disabled jobs are skipped and left untouched, and counted separately in the summary. List mode marks them `[disabled]` and leaves them out of the "would update" count. Set `SKIP_DISABLED_JOBS = false` to update them too.
- With `DRY_RUN = false`, each job's changes are saved together, once, after all steps succeed. If a step fails before the save, nothing is saved for that job and it is reloaded from disk, so it is not left half-updated. Fix the cause and re-run; jobs that are already done show ✅ and are not changed.
- If the save itself fails, the changes may already be on disk: Jenkins writes the job's `config.xml` before the rest of the save. The script says so for that job, and the summary counts these jobs; check their configuration.
- Run the script while no builds of the selected jobs are running. A running build can save its job on its own, and that save writes whatever the script has changed so far. If a later step then fails, those partial changes stay; re-running the script completes them.
- The summary counts skipped jobs (no change needed, excluded, or not an M2 Release job) and errors (including jobs that cannot see the settings file) separately.

## Reverting

`revert-build-jobs.groovy` undoes the changes this script makes. Run it from the Script Console the same way.

Jenkins keeps no earlier copy of a job's configuration unless the [Job Config History](https://plugins.jenkins.io/jobConfigHistory/) plugin is installed. So the revert script can't restore each job's exact previous state. Instead, it removes exactly what `update-build-jobs.groovy` adds. A setting that matches is removed even if someone configured it by hand before the update ran, so review the dry run first. If Job Config History is installed, restoring a job's earlier version from it is exact and is the better option for individual jobs.

### What it reverts

| Step | Revert |
|---|---|
| 1 | Removes the `maven-central-token` binding (`CENTRAL_TOKEN_USERNAME` / `CENTRAL_TOKEN_PASSWORD`). Other bindings are kept; a credentials section left empty is removed |
| 2 | Removes every file bound to `CENTRAL_SETTINGS_XML`, including `<file_id>` placeholder bindings. Other managed files are kept; a config files section left empty is removed |
| 3 | Removes `CENTRAL_PUBLISHING_TYPE=USER_MANAGED` from the EnvInject properties. Any other `CENTRAL_PUBLISHING_TYPE` value was set by hand, so it is reported and kept. An EnvInject section left empty is removed |
| 4 | Removes `-Dmaven.deploy.skip=true` from the release goals' `-Darguments`, and removes the whole `-Darguments="..."` if nothing else is in it. Also removes the flag where earlier versions of step 4 put it, after an unquoted `-Darguments` value. The flag inside another option's quoted value, such as `-Dlabel="… -Dmaven.deploy.skip=true …"`, is kept. `$` references in the goals are kept, and the result is checked the same way as in the update |
| 4b | Turns **Use Nexus3 Upload** back off |
| 5 | Removes the `nexus-sh` post-build step. `nexus-sh-mi` is never touched |
| 6 | Removes the `maven-central-sh` post-build step |
| 7 | Changes **Run only if build succeeds** back to `RESTORE_RUN_POST_STEPS_IF` (default: **Run regardless of build result**, the Maven job default). Jobs set to anything else are left alone |
| 8 | Changes a **Deploy artifacts to Maven repository** URL in `NEW_SNAPSHOT_REPO_URLS` (`https://maven.wso2.org/nexus/repository/snapshots/`, and the wrong `https://maven.wso2.org/nexus/repositories/snapshots/` an earlier update set; trailing `/` ignored) back to exactly `OLD_SNAPSHOT_REPO_URL`, `https://maven.wso2.org/nexus/content/repositories/snapshots/`, so jobs that had the `http://` form come back as `https://`. The repository ID and other settings are kept. Any other URL is left alone |

### Configuration

```groovy
def MODE                = "folder"         // "single" | "folder" | "all"
def SINGLE_JOB_NAME     = "my-folder/my-job"
def FOLDER_PATHS        = ["my-folder", "other-folder/sub"]
def EXCLUDED_FOLDERS    = ["iam-cloud"]    // never touched, in every mode
def SKIP_DISABLED_JOBS  = false            // false = disabled jobs are reverted too
def SHOW_UNCHANGED_JOBS = false            // false = print only jobs with something to revert
def DRY_RUN             = true
def REVERT_STEPS        = ["1", "2", "3", "4", "4b", "5", "6", "7", "8"]
def RESTORE_RUN_POST_STEPS_IF = Result.FAILURE
def OLD_SNAPSHOT_REPO_URL = "https://maven.wso2.org/nexus/content/repositories/snapshots/"   // what step 8 restores
def NEW_SNAPSHOT_REPO_URLS = [                                                            // what step 8 reverts
    "https://maven.wso2.org/nexus/repository/snapshots/",
    "https://maven.wso2.org/nexus/repositories/snapshots/",
]
```

| Mode | Behaviour |
|---|---|
| `single` | Reverts the job `SINGLE_JOB_NAME` |
| `folder` | Reverts the M2Release jobs under each folder in `FOLDER_PATHS`. Stops before changing anything if a path is not a folder |
| `all` | Checks every M2Release job in Jenkins and reverts the ones that have any of these changes |

Disabled jobs are reverted too by default, because the update may have changed a job before it was disabled. A reverted job stays disabled. With `SKIP_DISABLED_JOBS = true`, disabled jobs are left alone, and any that still have changes to revert are listed.

To keep some changes, remove their steps from `REVERT_STEPS`. For example, drop `"7"` to keep post-build steps from running after failed builds.

The revert script uses the same safety measures as the update:

- It defaults to `DRY_RUN = true`.
- Each job is saved once, after every step succeeds. A job that fails before the save is reloaded from disk and left unchanged. If the save itself fails, the revert may already be on disk; the script says so for that job, so check its configuration.
- Run the revert while no builds of the selected jobs are running. A running build can save its job on its own, and that save writes whatever has been reverted so far. If a later step then fails, those partial changes stay; re-running the revert completes them, because the steps already done no longer match.
- Running it again changes nothing.

The summary shows how many jobs were (or would be) reverted in each top-level folder.
