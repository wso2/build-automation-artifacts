#!/usr/bin/env groovy
// -------------------------------------------------------------------------------------
// Copyright (c) 2026 WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
//
// --------------------------------------------------------------------------------------

import jenkins.model.*
import hudson.model.*
import hudson.BulkChange
import org.jvnet.hudson.plugins.m2release.*

// Credentials Binding plugin
import org.jenkinsci.plugins.credentialsbinding.impl.SecretBuildWrapper
import org.jenkinsci.plugins.credentialsbinding.impl.UsernamePasswordMultiBinding

// Config File Provider plugin
import org.jenkinsci.plugins.configfiles.buildwrapper.ConfigFileBuildWrapper

// EnvInject plugin
import org.jenkinsci.plugins.envinject.EnvInjectBuildWrapper

// Folders plugin
import com.cloudbees.hudson.plugins.folder.AbstractFolder

// Managed Scripts plugin (post-build steps)
import org.jenkinsci.plugins.managedscripts.ScriptBuildStep

// ============================================================
// Reverts the changes update-build-jobs.groovy makes to Maven release jobs.
//
// Jenkins keeps no earlier copy of a job's configuration (unless the Job
// Config History plugin is installed), so this script cannot restore each
// job's exact previous state. Instead it removes exactly what
// update-build-jobs.groovy adds, step by step. Anything matching is removed
// even if it was configured by hand before that script ran, so check the
// dry-run output before applying.
// ============================================================

// ============================================================
// === CONFIGURATION — edit these before running           ===
// ============================================================

// Mode: "single" to revert one job, "folder" to revert all Maven-Release jobs
//       inside the folders in FOLDER_PATHS, "all" to check every Maven-Release
//       job in Jenkins and revert the ones that have these changes.
def MODE = "folder"   // "single" | "folder" | "all"

// Full job path for single-job mode  (e.g. "my-folder/my-job")
def SINGLE_JOB_NAME = "test-jobs/maven-tester-support"

// Jenkins folder paths for folder mode  (e.g. ["my-folder", "other-folder/sub"])
// Every direct or nested child that has an M2ReleaseBuildWrapper is reverted.
// If any path is not a folder, the script stops before changing anything.
def FOLDER_PATHS = [
    "test-jobs/test",
]

// Folders whose jobs must never be touched (prefix match on full job name).
// Applies to every mode, "all" included.
def EXCLUDED_FOLDERS = ["iam-cloud"]

// Disabled jobs are reverted too by default: update-build-jobs.groovy may have
// changed a job before it was disabled. Set to true to leave disabled jobs alone;
// the ones that still carry changes are then listed.
def SKIP_DISABLED_JOBS = false

// false: print only the jobs that have something to revert (or fail); jobs with
// nothing to revert are just counted. Keeps "all" mode readable.
def SHOW_UNCHANGED_JOBS = false

// Set to false to actually revert; true = report only (safe default)
def DRY_RUN = true

// The update-build-jobs.groovy steps to undo. Remove a step to keep its change.
//   "1"  maven-central-token binding (CENTRAL_TOKEN_USERNAME / CENTRAL_TOKEN_PASSWORD)
//   "2"  managed settings file bound to CENTRAL_SETTINGS_XML (any file ID)
//   "3"  CENTRAL_PUBLISHING_TYPE=USER_MANAGED in EnvInject Properties Content
//   "4"  -Dmaven.deploy.skip=true in the release goals' -Darguments
//   "4b" "Use Nexus3 Upload" turned back off
//   "5"  nexus-sh post-build step (nexus-sh-mi is never touched)
//   "6"  maven-central-sh post-build step
//   "7"  post-build steps set back from "Run only if build succeeds"
//   "8"  "Deploy artifacts to Maven repository" URL set back from any of
//        NEW_SNAPSHOT_REPO_URLS to OLD_SNAPSHOT_REPO_URL
def REVERT_STEPS = ["1", "2", "3", "4", "4b", "5", "6", "7", "8"]

// Step 7: what "Run only if build succeeds" is changed back to. FAILURE is the
// Maven job default, "Run regardless of build result". Only jobs currently set
// to SUCCESS are changed.
def RESTORE_RUN_POST_STEPS_IF = Result.FAILURE

// Step 8: a URL equal to any of NEW_SNAPSHOT_REPO_URLS (a trailing "/" is ignored
// when matching) is set to exactly OLD_SNAPSHOT_REPO_URL; any other URL is left
// alone. Jobs the update moved from an http:// snapshot URL come back as https://.
def OLD_SNAPSHOT_REPO_URL = "https://maven.wso2.org/nexus/content/repositories/snapshots/"
def NEW_SNAPSHOT_REPO_URLS = [
    "https://maven.wso2.org/nexus/repository/snapshots/",
    // Wrong Nexus 3 path an earlier version of the update script set.
    "https://maven.wso2.org/nexus/repositories/snapshots/",
]

// ============================================================
// === HELPERS
// ============================================================

/** Returns true when a job's full name starts with any excluded prefix. */
def isExcluded(Job job, List<String> excluded) {
    return excluded.any { job.getFullName().startsWith(it + "/") || job.getFullName() == it }
}

/** Whether a job is disabled ("Disable this project"). Job types without the setting count as enabled. */
def isDisabledJob(job) {
    try {
        return job.respondsTo("isDisabled") && job.isDisabled()
    } catch (Exception e) {
        return false
    }
}

// --- BEGIN collectFolderJobs (unit-tested on its own) ---
/**
 * Resolve the folder-mode paths and collect the jobs under them.
 *
 * folderPaths may be a list or a single string. Paths are trimmed, stripped of
 * leading and trailing "/", and de-duplicated, so "/my-folder/" is "my-folder". An
 * entry left empty by that ("", "/", null) is never dropped quietly: it is returned
 * in invalid, so the caller stops instead of running on the other folders. A path
 * inside another listed path is not walked again: its jobs come with the outer
 * folder.
 * isFolder(path) says whether a path names a Jenkins folder; allJobs are the
 * candidate jobs (anything with a fullName).
 *
 * Returns a map:
 *   invalid: the entries that are empty once cleaned, as given
 *   folders: the cleaned paths, in the order given
 *   missing: paths that are not folders
 *   nested : path → the listed folder that already contains it
 *   counts : path → number of jobs found under it (outer folders only)
 *   jobs   : the jobs, each once, grouped by folder in the order given
 */
def collectFolderJobs(folderPaths, List allJobs, Closure isFolder) {
    def given   = folderPaths instanceof Collection ? folderPaths : [folderPaths]
    def clean   = { it == null ? "" : it.toString().trim().replaceAll(/^\/+|\/+$/, "") }
    def invalid = given.findAll { !clean(it) }.collect { String.valueOf(it) }
    def folders = given.collect(clean).findAll { it }.unique()
    def missing = folders.findAll { !isFolder(it) }
    def nested  = [:]
    folders.each { path ->
        def outer = folders.find { it != path && path.startsWith(it + "/") }
        if (outer) nested[path] = outer
    }
    def seen   = new HashSet()
    def counts = [:]
    def jobs   = []
    folders.findAll { !nested.containsKey(it) }.each { path ->
        def found = allJobs.findAll { it.fullName.startsWith(path + "/") && seen.add(it.fullName) }
        counts[path] = found.size()
        jobs.addAll(found)
    }
    return [invalid: invalid, folders: folders, missing: missing, nested: nested, counts: counts, jobs: jobs]
}
// --- END collectFolderJobs ---

// --- BEGIN repoUrls (unit-tested on its own) ---
/**
 * Whether two repository URLs are the same, ignoring surrounding spaces and
 * trailing "/". A missing or blank URL never matches, not even another blank one.
 */
def sameRepoUrl(String a, String b) {
    def norm = { String u -> u == null ? "" : u.trim().replaceAll(/\/+$/, "") }
    def x = norm(a)
    return x != "" && x == norm(b)
}
// --- END repoUrls ---

// --- BEGIN removeFromDarguments (unit-tested on its own) ---
/**
 * Where the first -Darguments option is in the goals, or null when there is none:
 * [start, end, quote, inner]. A value in "..." or '...' ends at its closing quote,
 * and inner is the text between the quotes. Any other value ends at the first
 * whitespace outside quotes, the way Jenkins splits the goals into arguments, so
 * -Darguments=-Dx="a b" is one option; quote is then "" and inner is the raw value.
 */
def findDarguments(String goals) {
    def m = (goals =~ /-Darguments\s*=\s*/)
    if (!m.find()) return null
    int start = m.start()
    int i = m.end()
    def first = i < goals.length() ? goals.substring(i, i + 1) : ""
    if (first == '"' || first == "'") {
        int close = goals.indexOf(first, i + 1)
        if (close >= 0) return [start: start, end: close + 1, quote: first, inner: goals.substring(i + 1, close)]
    }
    String open = null
    int j = i
    while (j < goals.length()) {
        def c = goals.substring(j, j + 1)
        if (open != null) { if (c == open) open = null }
        else if (c == '"' || c == "'") open = c
        else if (Character.isWhitespace(c.charAt(0))) break
        j++
    }
    return [start: start, end: j, quote: "", inner: goals.substring(i, j)]
}

/**
 * `s` without `flag` where it stands as a whole argument outside quotes, together
 * with the whitespace before it. A flag inside another option's quoted value,
 * such as -Dlabel="a -Dmaven.deploy.skip=true b", is kept.
 */
def dropToken(String s, String flag) {
    def out = new StringBuilder()
    String open = null
    int i = 0
    while (i < s.length()) {
        if (open == null && s.startsWith(flag, i) &&
                (i == 0 || Character.isWhitespace(s.charAt(i - 1))) &&
                (i + flag.length() == s.length() || Character.isWhitespace(s.charAt(i + flag.length())))) {
            int k = out.length()
            while (k > 0 && Character.isWhitespace(out.charAt(k - 1))) k--
            out.setLength(k)
            i += flag.length()
            continue
        }
        def c = s.substring(i, i + 1)
        if (open != null) { if (c == open) open = null }
        else if (c == '"' || c == "'") open = c
        out.append(c)
        i++
    }
    return out.toString()
}

/**
 * Release goals without `flag`: the reverse of update-build-jobs.groovy's step 4.
 *
 * The flag is removed from the -Darguments value. A value left empty is removed
 * whole, as when step 4 appended -Darguments="flag" to goals that had none. In an
 * unquoted value that contains quotes, the flag is removed from where step 4 puts
 * it: inside the last quoted part, or as a quoted part of its own at the end. The
 * flag is also removed where it stands on its own in the goals, outside quotes:
 * an earlier version of step 4 put it there after an unquoted -Darguments value.
 * Returns the goals unchanged when the flag is not there.
 *
 * Edited by position, not with replaceFirst, so "$" in the goals (for example
 * -Dgpg.passphrase=$GPG_PASSPHRASE) is kept as is.
 */
def removeFromDarguments(String goals, String flag) {
    goals = goals ?: ""
    def d = findDarguments(goals)
    if (d == null) {
        def without = dropToken(goals, flag)
        return without == goals ? goals : without.trim()
    }
    def left  = goals.substring(0, d.start)
    def right = goals.substring(d.end)
    String inner = d.inner
    String newInner = inner
    if (!d.quote && (inner.contains('"') || inner.contains("'"))) {
        def f = java.util.regex.Pattern.quote(flag)
        def own = (inner =~ /(["'])\s+${f}\1$/)          // ..." flag"  (added as a part of its own)
        def last = (inner =~ /\s+${f}(?=["']$)/)           // ...flag"    (inside the last quoted part)
        if (own.find()) newInner = inner.substring(0, own.start())
        else if (last.find()) newInner = inner.substring(0, last.start()) + inner.substring(last.end())
    }
    newInner = dropToken(newInner, flag)

    def newLeft  = dropToken(left, flag)
    def newRight = dropToken(right, flag)
    if (newLeft == left && newRight == right && newInner == inner) return goals

    newInner = newInner.trim()
    def block = newInner ? "-Darguments=${d.quote}${newInner}${d.quote}".toString() : ""
    return [newLeft.replaceAll(/\s+$/, ""), block, newRight.replaceAll(/^\s+/, "")].findAll { it }.join(" ")
}
// --- END removeFromDarguments ---

/** A field by name, looked up through the class hierarchy, or null. */
def findField(Class cls, String fieldName) {
    while (cls != null) {
        try { return cls.getDeclaredField(fieldName) } catch (NoSuchFieldException e) {}
        cls = cls.getSuperclass()
    }
    return null
}

/**
 * Set an EnvInject section's Properties Content. EnvInjectJobPropertyInfo has no
 * setter: the content lives in the protected field propertiesContent of its
 * superclass EnvInjectInfo, set only by the constructor. So the field is written
 * directly, with null for empty content as the constructor stores it.
 */
def setEnvInjectContent(info, String content) {
    def value = content?.trim() ? content : null
    Class cls = info.getClass()
    while (cls != null) {
        try {
            def field = cls.getDeclaredField("propertiesContent")
            field.setAccessible(true)
            field.set(info, value)
            return
        } catch (NoSuchFieldException e) {
            cls = cls.getSuperclass()
        }
    }
    throw new IllegalStateException("No propertiesContent field in ${info.getClass().name}: cannot change EnvInject Properties Content")
}

/**
 * True when an EnvInject wrapper would do nothing with `propertiesContent` as its
 * Properties Content: every other setting is blank too.
 */
def envInjectIsEmpty(info, String propertiesContent) {
    if (info == null) return true
    def values = ["getPropertiesFilePath", "getScriptFilePath", "getScriptContent", "getGroovyScriptContent"]
            .findAll { info.respondsTo(it) }
            .collect { info."${it}"() }
    values << propertiesContent
    if (info.respondsTo("getSecureGroovyScript")) values << info.getSecureGroovyScript()?.getScript()
    return values.every { !(it?.toString()?.trim()) }
}

/**
 * Undo update-build-jobs.groovy's steps on one Maven job.
 * Returns true if anything was reverted (or would be in dry-run), false if
 * there was nothing to revert.
 */
def revertJob(job, boolean dryRun, List steps, Result restoreRunIf, Map snapshotUrls, Closure log) {
    def wrappers  = job.getBuildWrappersList()
    def m2Release = wrappers.find { it instanceof M2ReleaseBuildWrapper }
    if (!m2Release) {
        log("  ⏭️  No M2ReleaseBuildWrapper found — skipping.")
        return false
    }

    def changed = false
    def want    = { String step -> step in steps }

    // ------------------------------------------------------------------
    // 1. Credentials Binding — the maven-central-token binding
    // ------------------------------------------------------------------
    if (want("1")) {
        def credWrappers = wrappers.findAll { it instanceof SecretBuildWrapper }
        def isOurs = {
            it instanceof UsernamePasswordMultiBinding &&
            it.credentialsId == "maven-central-token" &&
            it.usernameVariable == "CENTRAL_TOKEN_USERNAME" &&
            it.passwordVariable == "CENTRAL_TOKEN_PASSWORD"
        }
        def found = credWrappers.findAll { w -> w.getBindings().any(isOurs) }
        if (found) {
            found.each { w ->
                def emptied = w.getBindings().every(isOurs)
                log("  ➖ [1] Removing the maven-central-token binding (CENTRAL_TOKEN_USERNAME/CENTRAL_TOKEN_PASSWORD)" +
                        (emptied ? "; no other bindings left, so removing the credentials section too." : "."))
                if (!dryRun) {
                    w.getBindings().removeAll(isOurs)
                    if (emptied) wrappers.remove(w)
                }
            }
            changed = true
        } else {
            log("  ✅ [1] No maven-central-token binding.")
        }
    }

    // ------------------------------------------------------------------
    // 2. Config File Provider — every file bound to CENTRAL_SETTINGS_XML,
    //    including "<file_id>" placeholder bindings
    // ------------------------------------------------------------------
    if (want("2")) {
        def isOurs = { it.variable == "CENTRAL_SETTINGS_XML" }
        def found  = wrappers.findAll { it instanceof ConfigFileBuildWrapper && it.getManagedFiles().any(isOurs) }
        if (found) {
            found.each { w ->
                def ids     = w.getManagedFiles().findAll(isOurs)*.fileId
                def emptied = w.getManagedFiles().every(isOurs)
                log("  ➖ [2] Removing \$CENTRAL_SETTINGS_XML binding(s) to ${ids.collect { "'${it}'" }.join(', ')}" +
                        (emptied ? "; no other files left, so removing the config files section too." : "."))
                if (!dryRun) {
                    w.getManagedFiles().removeAll(isOurs)
                    if (emptied) wrappers.remove(w)
                }
            }
            changed = true
        } else {
            log("  ✅ [2] Nothing bound to \$CENTRAL_SETTINGS_XML.")
        }
    }

    // ------------------------------------------------------------------
    // 3. EnvInject — CENTRAL_PUBLISHING_TYPE=USER_MANAGED
    //    Any other value was set by hand, so it is reported and kept.
    // ------------------------------------------------------------------
    if (want("3")) {
        def envLine    = "CENTRAL_PUBLISHING_TYPE=USER_MANAGED"
        def envWrapper = wrappers.find { it instanceof EnvInjectBuildWrapper }
        def info       = envWrapper?.getInfo()
        def content    = info?.getPropertiesContent() ?: ""
        def lines      = content.split(/\r?\n/, -1) as List
        def kept       = lines.findAll { it.trim() != envLine }
        if (kept.size() != lines.size()) {
            def newContent = kept.join("\n").replaceAll(/\s+$/, "")
            // Decided from the projected content, so the dry run reports it too.
            def leftEmpty  = envInjectIsEmpty(info, newContent)
            log("  ➖ [3] Removing '${envLine}' from EnvInject Properties Content" +
                    (leftEmpty ? "; nothing else is set, so removing the EnvInject section too." : "."))
            if (!dryRun) {
                setEnvInjectContent(info, newContent)
                if (leftEmpty) wrappers.remove(envWrapper)
            }
            changed = true
        } else {
            def other = lines.find { it.trim().startsWith("CENTRAL_PUBLISHING_TYPE=") }
            if (other) {
                log("  ⚠️  [3] '${other.trim()}' was not set by update-build-jobs.groovy — kept.")
            } else {
                log("  ✅ [3] No CENTRAL_PUBLISHING_TYPE in EnvInject Properties Content.")
            }
        }
    }

    // ------------------------------------------------------------------
    // 4. Release goals — remove -Dmaven.deploy.skip=true
    //    (getReleaseGoals() exists but there is no setter, so the field is
    //    written via reflection, as update-build-jobs.groovy does)
    // ------------------------------------------------------------------
    if (want("4")) {
        def skipFlag = "-Dmaven.deploy.skip=true"
        def field    = findField(m2Release.getClass(), "releaseGoals")
        if (field == null) {
            log("  ⚠️  [4] Cannot find field 'releaseGoals' via reflection — skipping goals revert.")
        } else {
            field.setAccessible(true)
            def goals    = (field.get(m2Release) ?: "") as String
            def newGoals = removeFromDarguments(goals, skipFlag)
            if (newGoals == goals) {
                log("  ✅ [4] '${skipFlag}' not in the release goals.")
            } else {
                log("  ➖ [4] Removing '${skipFlag}' from Goals and Options:")
                log("       Old: ${goals}")
                log("       New: ${newGoals}")
                if (!dryRun) field.set(m2Release, newGoals)
                changed = true
            }
        }
    }

    // ------------------------------------------------------------------
    // 4b. Turn "Use Nexus3 Upload" back off
    // ------------------------------------------------------------------
    if (want("4b")) {
        def field = ["useNexus3", "nexus3Upload", "useNexus3Upload"].findResult { findField(m2Release.getClass(), it) }
        if (field == null) {
            log("  ⚠️  [4b] Cannot find the Nexus3 boolean field via reflection — skipping.")
        } else {
            field.setAccessible(true)
            if (field.get(m2Release)) {
                log("  ➖ [4b] Turning off 'Use Nexus3 Upload' (field: ${field.name}).")
                if (!dryRun) field.set(m2Release, false)
                changed = true
            } else {
                log("  ✅ [4b] 'Use Nexus3 Upload' is already off.")
            }
        }
    }

    // ------------------------------------------------------------------
    // 5 & 6. Post-build steps nexus-sh and maven-central-sh
    //    nexus-sh-mi is never added by update-build-jobs.groovy, so it stays.
    // ------------------------------------------------------------------
    def postSteps = job.getPostbuilders()
    [["5", "nexus-sh"], ["6", "maven-central-sh"]].each { step, scriptId ->
        if (!want(step)) return
        def found = postSteps.findAll { it instanceof ScriptBuildStep && it.buildStepId == scriptId }
        if (found) {
            log("  ➖ [${step}] Removing post-build step '${scriptId}'" + (found.size() > 1 ? " (${found.size()} copies)." : "."))
            if (!dryRun) found.each { postSteps.remove(it) }
            changed = true
        } else {
            log("  ✅ [${step}] No '${scriptId}' post-build step.")
        }
    }

    // ------------------------------------------------------------------
    // 7. Post-step run condition: "Run only if build succeeds" back to
    //    RESTORE_RUN_POST_STEPS_IF. Any other value was set by hand.
    // ------------------------------------------------------------------
    if (want("7")) {
        if (job.respondsTo("getRunPostStepsIfResult") && job.respondsTo("setRunPostStepsIfResult")) {
            def current = job.getRunPostStepsIfResult()
            if (current == Result.SUCCESS && restoreRunIf != Result.SUCCESS) {
                log("  ↩️  [7] Post-build steps run only if the build succeeds; changing back to ${restoreRunIf}" +
                        (restoreRunIf == Result.FAILURE ? " (run regardless of build result)." : "."))
                if (!dryRun) job.setRunPostStepsIfResult(restoreRunIf)
                changed = true
            } else {
                log("  ✅ [7] Post-build run condition is ${current}, not the one update-build-jobs.groovy sets — kept.")
            }
        } else {
            log("  ⚠️  [7] This job type has no post-step run condition (${job.getClass().simpleName}) — skipped.")
        }
    }

    // ------------------------------------------------------------------
    // 8. "Deploy artifacts to Maven repository" — snapshot repository URL
    //    from any of NEW_SNAPSHOT_REPO_URLS back to exactly OLD_SNAPSHOT_REPO_URL. The
    //    step's fields are final, so it is replaced by a copy with the old URL
    //    and all its other settings.
    // ------------------------------------------------------------------
    if (want("8")) {
        def publishers = job.respondsTo("getPublishersList") ? job.getPublishersList() : null
        def deployers  = publishers ? publishers.findAll { it.getClass().name == "hudson.maven.RedeployPublisher" } : []
        if (deployers.isEmpty()) {
            log("  ✅ [8] No 'Deploy artifacts to Maven repository' step.")
        }
        deployers.each { p ->
            if (snapshotUrls.newUrls.any { sameRepoUrl(p.url, it as String) }) {
                def url = snapshotUrls.oldUrl.trim()
                log("  ↩️  [8] Snapshot repository URL: '${p.url}' → '${url}' (repository ID '${p.id}' kept).")
                if (!dryRun) {
                    publishers.replace(p, p.getClass().newInstance(p.id, url, p.uniqueVersion, p.evenIfUnstable, p.releaseEnvVar))
                }
                changed = true
            } else {
                log("  ✅ [8] Repository URL '${p.url}' is not in NEW_SNAPSHOT_REPO_URLS — kept.")
            }
        }
    }

    return changed
}

// ============================================================
// === MAIN
// ============================================================

def jenkins = Jenkins.get()

def unknownSteps = REVERT_STEPS.collect { it.toString() } - ["1", "2", "3", "4", "4b", "5", "6", "7", "8"]
if (unknownSteps) {
    println "❌ Unknown step(s) in REVERT_STEPS: ${unknownSteps}. Use \"1\", \"2\", \"3\", \"4\", \"4b\", \"5\", \"6\", \"7\", \"8\"."
    return
}
// A blank entry would match a deploy step that has no URL at all, so every entry must be set.
if ("8" in REVERT_STEPS.collect { it.toString() } &&
        (!OLD_SNAPSHOT_REPO_URL?.trim() || !(NEW_SNAPSHOT_REPO_URLS instanceof Collection) ||
         NEW_SNAPSHOT_REPO_URLS.isEmpty() || NEW_SNAPSHOT_REPO_URLS.any { !it?.toString()?.trim() })) {
    println "❌ OLD_SNAPSHOT_REPO_URL and NEW_SNAPSHOT_REPO_URLS (a list with no empty entries) must both be set for step 8. Nothing changed."
    return
}
def steps = REVERT_STEPS.collect { it.toString() }
if (!steps) {
    println "❌ REVERT_STEPS is empty: nothing to revert."
    return
}

def jobsToProcess = []
def folderReport  = []

def isFolder = { String path -> jenkins.getItemByFullName(path) instanceof AbstractFolder }

// All build jobs, excluding MavenModule sub-modules (they are not top-level
// jobs and have no getBuildWrappersList).
def buildJobs = { jenkins.getAllItems(hudson.model.AbstractProject).findAll { !(it instanceof hudson.maven.MavenModule) } }

if (MODE == "single") {
    def job = jenkins.getItemByFullName(SINGLE_JOB_NAME)
    if (job == null) {
        println "❌ Job not found: '${SINGLE_JOB_NAME}' (job names are case-sensitive). Nothing changed."
        return
    }
    if (!(job instanceof hudson.model.AbstractProject)) {
        println "❌ '${SINGLE_JOB_NAME}' is not a build job (type: ${job.getClass().simpleName}). Nothing changed."
        return
    }
    jobsToProcess << job

} else if (MODE == "folder") {
    def found = collectFolderJobs(FOLDER_PATHS, buildJobs(), isFolder)
    if (found.invalid) {
        println "❌ FOLDER_PATHS has an entry that is empty or only \"/\": ${found.invalid.collect { "'${it}'" }.join(', ')}."
        println "   Remove it, or use MODE = \"all\" to revert every job. Nothing changed."
        return
    }
    if (found.folders.isEmpty()) {
        println "❌ FOLDER_PATHS is empty. List at least one folder, e.g. [\"my-folder\"], or use MODE = \"all\"."
        return
    }
    // Stop on any bad path, so a typo never leaves a folder silently unreverted.
    if (found.missing) {
        found.missing.each { path ->
            def item = jenkins.getItemByFullName(path)
            if (item == null) {
                println "❌ Folder not found: '${path}'"
            } else {
                println "❌ '${path}' is not a folder (type: ${item.getClass().simpleName})."
            }
        }
        println "   Folder paths are case-sensitive. Nothing changed."
        return
    }
    found.folders.each { path ->
        if (found.nested.containsKey(path)) {
            folderReport << "  ${path}  — inside '${found.nested[path]}', its jobs are already included".toString()
        } else {
            folderReport << "  ${path}  — ${found.counts[path]} job(s)".toString()
        }
    }
    jobsToProcess.addAll(found.jobs)

} else if (MODE == "all") {
    jobsToProcess.addAll(buildJobs())

} else {
    println "❌ Unknown MODE '${MODE}'. Use 'single', 'folder' or 'all'."
    return
}

def excludedJobs = jobsToProcess.findAll { isExcluded(it, EXCLUDED_FOLDERS) }
jobsToProcess.removeAll(excludedJobs)

println "=" * 70
println "Revert of update-build-jobs.groovy"
println "Mode         : ${MODE}"
println "Dry-run      : ${DRY_RUN}"
println "Disabled jobs: ${SKIP_DISABLED_JOBS ? 'skipped (SKIP_DISABLED_JOBS = true)' : 'reverted too'}"
println "Steps        : ${steps.join(', ')}"
if ("8" in steps) println "Snapshot URL : ${NEW_SNAPSHOT_REPO_URLS.join(', ')} → ${OLD_SNAPSHOT_REPO_URL}"
if (folderReport) {
    println "Folders      :"
    folderReport.each { println it }
}
println "Jobs to check: ${jobsToProcess.size()}" +
        (excludedJobs ? " (${excludedJobs.size()} more skipped: under EXCLUDED_FOLDERS ${EXCLUDED_FOLDERS})" : "")
if (!SHOW_UNCHANGED_JOBS) {
    println "Showing only jobs with something to revert (SHOW_UNCHANGED_JOBS = false)."
}
println "=" * 70

int revertedCount  = 0
int unchangedCount = 0
int notReleaseCount = 0
int disabledSkipped = 0
int errorCount     = 0
int saveFailCount  = 0   // errors raised by the save itself: the job may already be saved
def revertedByFolder = [:].withDefault { 0 }   // top-level folder → jobs reverted

jobsToProcess.each { job ->
    // Only Maven release jobs were changed by update-build-jobs.groovy. Some job
    // types have no build wrappers at all: they are not release jobs either.
    boolean isRelease = false
    try {
        isRelease = job.getBuildWrappersList().any { it instanceof M2ReleaseBuildWrapper }
    } catch (Exception ignored) {}
    if (!isRelease) {
        notReleaseCount++
        if (SHOW_UNCHANGED_JOBS) println "\n⏭️  ${job.fullName}: no M2ReleaseBuildWrapper — skipped."
        return
    }

    boolean disabled = isDisabledJob(job)
    if (disabled && SKIP_DISABLED_JOBS) {
        // Check, without changing anything, whether it still carries changes,
        // so a skipped job is never silently left half-migrated.
        def pending = false
        try {
            pending = revertJob(job, true, steps, RESTORE_RUN_POST_STEPS_IF,
                                [oldUrl: OLD_SNAPSHOT_REPO_URL, newUrls: NEW_SNAPSHOT_REPO_URLS], { String line -> })
        } catch (Exception ignored) {}
        if (pending) {
            println "\n⏸️  Skipping disabled job: ${job.fullName} — it has changes to revert (SKIP_DISABLED_JOBS = true)."
        } else if (SHOW_UNCHANGED_JOBS) {
            println "\n⏸️  Skipping disabled job: ${job.fullName} — nothing to revert."
        }
        disabledSkipped++
        return
    }

    // Each job's lines are held back until we know whether it has anything
    // to revert, so SHOW_UNCHANGED_JOBS = false can leave the rest out.
    def lines = ["", "🔍 Processing: ${job.fullName}${disabled ? ' (disabled)' : ''}".toString()]
    def log   = { String line -> lines << line }
    def flush = { lines.each { println it } }

    // Save each job once, at the end, so a failure partway through never
    // leaves it half-reverted on disk.
    def bulk = DRY_RUN ? null : new BulkChange(job)
    boolean saving = false
    try {
        if (revertJob(job, DRY_RUN, steps, RESTORE_RUN_POST_STEPS_IF,
                      [oldUrl: OLD_SNAPSHOT_REPO_URL, newUrls: NEW_SNAPSHOT_REPO_URLS], log)) {
            if (!DRY_RUN) {
                saving = true
                bulk.commit()
                saving = false
                log("  💾 Reverted and saved.")
            } else {
                log("  📝 [DRY-RUN] Would be reverted.")
            }
            revertedCount++
            def parts = job.getFullName().tokenize("/")
            revertedByFolder[parts.size() > 1 ? parts[0] : "(top level)"]++
            flush()
        } else {
            log("  🔸 Nothing to revert.")
            unchangedCount++
            if (SHOW_UNCHANGED_JOBS) flush()
        }
    } catch (Exception e) {
        log("  ❌ ERROR processing '${job.fullName}': ${e.getClass().simpleName}: ${e.getMessage()}")
        e.printStackTrace()
        errorCount++
        if (!DRY_RUN) {
            // The edits made before the failure are still in memory: drop them.
            bulk.abort()
            if (saving) {
                // Jenkins writes config.xml before the rest of save(), so an error
                // raised by the save does not mean nothing was written.
                saveFailCount++
                log("  ⚠️  The save itself failed, after Jenkins may already have written the job's config.xml.")
                log("     The revert may be saved. Check the job's configuration.")
            }
            try {
                job.doReload()
                log(saving ? "  ↩️  The job was reloaded from disk: it now holds whatever the save wrote."
                           : "  ↩️  Nothing saved: the job was reloaded from disk, unchanged by this run.")
            } catch (Exception reloadError) {
                log("  ⚠️  ${saving ? 'The save outcome is unknown' : 'Nothing saved'}, but reloading the job failed (${reloadError.getClass().simpleName}: ${reloadError.getMessage()}).")
                log("     Its in-memory config may hold this run's edits while the file on disk does not, and a re-run")
                log("     would then find nothing to revert. Reload it, with Jenkins.get().getItemByFullName('${job.fullName}').doReload()")
                log("     in the Script Console or by restarting Jenkins, and check its Goals and Options before running again.")
            }
        }
        flush()
    } finally {
        bulk?.abort()   // does nothing after commit()
    }
}

println "\n" + "=" * 70
println "Summary: ${revertedCount} job(s) ${DRY_RUN ? 'would be reverted' : 'reverted'}, " +
        "${unchangedCount} release job(s) with nothing to revert, " +
        "${notReleaseCount} job(s) without M2Release skipped, " +
        (SKIP_DISABLED_JOBS ? "${disabledSkipped} disabled skipped, " : "") +
        "${excludedJobs.size()} excluded, ${errorCount} error(s)."
if (revertedByFolder) {
    println "${DRY_RUN ? 'Would be reverted' : 'Reverted'}, by folder:"
    revertedByFolder.sort { it.key }.each { folder, n -> println "  ${folder}: ${n}" }
}
if (errorCount > 0) {
    println "⚠️  ${errorCount} job(s) failed — see ❌ lines above for details."
    if (saveFailCount > 0) {
        println "⚠️  ${saveFailCount} of them failed while saving: their revert may already be saved. Check those jobs."
    }
}
if (DRY_RUN) {
    println "⚠️  DRY_RUN=true — no changes were written. Set DRY_RUN=false to apply."
}
println "=" * 70
