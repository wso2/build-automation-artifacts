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
import hudson.util.DescribableList
import hudson.BulkChange
import org.jvnet.hudson.plugins.m2release.*

// Credentials Binding plugin
import org.jenkinsci.plugins.credentialsbinding.impl.SecretBuildWrapper
import org.jenkinsci.plugins.credentialsbinding.MultiBinding
import org.jenkinsci.plugins.credentialsbinding.impl.UsernamePasswordMultiBinding

// Config File Provider plugin
import org.jenkinsci.plugins.configfiles.buildwrapper.ConfigFileBuildWrapper
import org.jenkinsci.plugins.configfiles.buildwrapper.ManagedFile

// EnvInject plugin
import org.jenkinsci.plugins.envinject.EnvInjectBuildWrapper
import org.jenkinsci.plugins.envinject.EnvInjectJobPropertyInfo

// Config File Provider plugin: where managed files are stored
import org.jenkinsci.plugins.configfiles.GlobalConfigFiles
import org.jenkinsci.plugins.configfiles.folder.FolderConfigFileProperty
import com.cloudbees.hudson.plugins.folder.AbstractFolder

// Managed Scripts plugin (post-build steps)
import org.jenkinsci.plugins.managedscripts.ScriptBuildStep

// ============================================================
// === CONFIGURATION — edit these before running           ===
// ============================================================

// Mode: "single" to update one job, "folder" to update all Maven-Release jobs
//       inside the folders in FOLDER_PATHS, "list" to preview the jobs under
//       FOLDER_PATHS without changing anything (or, with FOLDER_PATHS = [],
//       every job and every folder that holds release jobs).
def MODE = "folder"   // "single" | "folder" | "list"

// Full job path for single-job mode  (e.g. "my-folder/my-job")
def SINGLE_JOB_NAME = "test-jobs/maven-tester-support"

// Jenkins folder paths for folder and list modes  (e.g. ["my-folder", "other-folder/sub"])
// Every direct or nested child that has an M2ReleaseBuildWrapper will be updated.
// Each job is processed once, even when listed folders overlap. If any path is
// not a folder, the script stops before changing anything.
def FOLDER_PATHS = [
    "test-jobs/test",
]

// Folders whose jobs must never be touched (prefix match on full job name)
def EXCLUDED_FOLDERS = ["iam-cloud"]

// Only enabled jobs are updated. Disabled jobs are reported and left untouched;
// set to false to update them too.
def SKIP_DISABLED_JOBS = true

// Set to false to actually apply changes; true = report only (safe default)
def DRY_RUN = true

// ID of the managed Maven settings.xml that maven-central.sh reads through
// $CENTRAL_SETTINGS_XML (Manage Jenkins → Managed files, or a folder's Config Files).
// The script refuses to run while this is still the placeholder, and skips any job
// that cannot see the file.
def SETTINGS_FILE_ID = "<file_id>"

// Post-build steps (nexus-sh, maven-central-sh) run only when the build result is
// at least this good. SUCCESS = "Run only if build succeeds", so a failed release
// build is never uploaded to Nexus or published to Maven Central.
def RUN_POST_STEPS_IF = Result.SUCCESS

// Step 8: "Deploy artifacts to Maven repository" (snapshot deployment) is moved
// to the Nexus 3 snapshots repository. A URL equal to any of
// OLD_SNAPSHOT_REPO_URLS (a trailing "/" is ignored when matching) is set to
// exactly NEW_SNAPSHOT_REPO_URL. Any other URL, releases ones included, is left
// alone: releases are handled separately.
def OLD_SNAPSHOT_REPO_URLS = [
    "https://maven.wso2.org/nexus/content/repositories/snapshots/",   // Nexus 2
    "http://maven.wso2.org/nexus/content/repositories/snapshots/",    // Nexus 2
    // Wrong Nexus 3 path an earlier version of this script set; deploys to it
    // fail with "400 Bad Request". Listed so a rerun corrects those jobs.
    "https://maven.wso2.org/nexus/repositories/snapshots/",
]
def NEW_SNAPSHOT_REPO_URL = "https://maven.wso2.org/nexus/repository/snapshots/"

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

/**
 * Where a managed config file with this ID is stored: "global", or the folders
 * that hold it. Returns null when no such file exists anywhere.
 */
def configFileHome(String fileId) {
    def homes = []
    def global = GlobalConfigFiles.get().getById(fileId)
    if (global) homes << "global '${global.name}'"
    Jenkins.get().getAllItems(AbstractFolder).each { folder ->
        def c = folder.getProperties().get(FolderConfigFileProperty)?.getById(fileId)
        if (c) homes << "folder '${folder.fullName}' ('${c.name}')"
    }
    return homes ? homes.join(", ") : null
}

/**
 * Whether a job can use a managed config file, using the same lookup as the
 * Config File Provider plugin: the job's folder, each parent folder, then global.
 * Returns where it was found, or null.
 */
def configFileVisibleFrom(job, String fileId) {
    def parent = job.getParent()
    while (parent != null) {
        if (parent instanceof AbstractFolder &&
                parent.getProperties().get(FolderConfigFileProperty)?.getById(fileId)) {
            return "folder '${parent.fullName}'"
        }
        if (parent instanceof Jenkins) {
            return GlobalConfigFiles.get().getById(fileId) ? "global" : null
        }
        parent = parent.getParent()
    }
    return null
}

// --- BEGIN normalizeFileBinding (unit-tested on its own) ---
/**
 * Make `variable` bound to exactly one managed file, `fileId`, across the job's
 * "Provide Configuration files" sections (fileLists: one list of entries per section).
 *
 * Returns null when nothing is bound to `variable` yet (the caller adds an entry),
 * an empty list when it is already bound once to `fileId`, or the list of actions
 * taken (or that would be taken in dry-run):
 *   - an entry with another file ID (for example the "<file_id>" placeholder)
 *     is switched to `fileId` when no correct entry exists,
 *   - every other entry for `variable` is removed, so it is never bound twice.
 * Entries for other variables are left alone. makeEntry(fileId, target, variable)
 * creates a new entry.
 */
def normalizeFileBinding(List fileLists, String fileId, String variable, boolean dryRun, Closure makeEntry) {
    def bound = []   // [list, entry] pairs
    fileLists.each { list -> list.each { entry -> if (entry.variable == variable) bound << [list, entry] } }
    if (bound.isEmpty()) return null

    def actions = []
    def keep = bound.find { it[1].fileId == fileId }
    if (keep == null) {
        keep = bound[0]
        actions << "switch '${keep[1].fileId}' → '${fileId}'".toString()
        if (!dryRun) {
            def list = keep[0]
            def idx  = list.findIndexOf { it.is(keep[1]) }
            list.set(idx, makeEntry(fileId, keep[1].targetLocation ?: "", variable))
        }
    }
    bound.each { pair ->
        if (pair.is(keep)) return
        actions << "remove extra binding '${pair[1].fileId}'".toString()
        if (!dryRun) {
            def list = pair[0]
            list.removeAt(list.findIndexOf { it.is(pair[1]) })
        }
    }
    return actions
}
// --- END normalizeFileBinding ---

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

// --- BEGIN goalsArgs (unit-tested on its own; identical in both scripts) ---
/**
 * Split release goals into arguments exactly as Jenkins does for a Maven job
 * (hudson.Util.tokenize, that is hudson.util.QuotedStringTokenizer):
 *   - space, tab, newline, carriage return and form feed separate arguments;
 *   - "..." and '...' group text, also in the middle of an argument, and the
 *     quotes are dropped;
 *   - a backslash escapes the next character, outside quotes too, except as an
 *     argument's first character. It is dropped before \ " ' or a space and kept
 *     before anything else; one left at the very end is dropped.
 * Returns one map per argument:
 *   start, end: its raw text is goals.substring(start, end)
 *   text      : the argument as Maven receives it
 *   pos, escBy: for text's k-th character, its index in the goals, and the index
 *               of the backslash that escapes it (-1 for none)
 *   quotes    : [open, close] goals indexes of its quoted parts; close is -1 when
 *               the goals end inside the quotes
 *   dangling  : true when it ends with a backslash that escapes nothing
 */
def scanGoals(String goals) {
    String delims    = " \t\n\r\f"
    String escapable = "\\\"' "
    def args = []
    def arg  = null
    int state = 0          // 0 between arguments, 1 in one, 2 inside '...', 3 inside "..."
    boolean escape = false
    boolean started = false
    int open = -1
    def add = { String ch, int p, int by -> arg.chars.append(ch); arg.pos << p; arg.escBy << by }
    for (int i = 0; i < goals.length(); i++) {
        String c = goals.substring(i, i + 1)
        if (state == 0) {
            if (delims.contains(c)) continue
            arg = [start: i, end: goals.length(), chars: new StringBuilder(), pos: [], escBy: [], quotes: [], dangling: false]
            args << arg
            if (c == "'" || c == '"') {
                open = i; state = c == "'" ? 2 : 3; started = false
            } else {
                add(c, i, -1); state = 1; started = true
            }
            continue
        }
        started = true
        if (escape) {
            escape = false
            if (escapable.contains(c)) {
                add(c, i, i - 1)
            } else {
                add("\\", i - 1, -1); add(c, i, -1)
            }
        } else if (state == 1 && delims.contains(c)) {
            arg.end = i; state = 0
        } else if (state == 1 && (c == "'" || c == '"')) {
            open = i; state = c == "'" ? 2 : 3
        } else if (state > 1 && c == (state == 2 ? "'" : '"')) {
            arg.quotes << [open, i]; state = 1
        } else if (c == "\\") {
            escape = true
        } else {
            add(c, i, -1)
        }
    }
    if (state != 0) {
        if (!started) {
            args.remove(args.size() - 1)     // a lone opening quote at the very end
        } else {
            if (state > 1) arg.quotes << [open, -1]
            arg.dangling = escape
        }
    }
    args.each { it.text = it.chars.toString(); it.remove("chars") }
    return args
}

/**
 * Where `flag` stands as a word of its own in a -Darguments value. The release
 * plugin splits the value at whitespace and keeps "..." and '...' together, so a
 * flag inside quotes that close is part of another word. Returns [from, to) ranges
 * of the value to delete: each such flag with the one whitespace character before
 * it, the space step 4 adds, or with the whitespace after it when it comes first.
 */
def flagSpans(String value, String flag) {
    def spans = []
    String open = null
    int i = 0
    while (i < value.length()) {
        String c = value.substring(i, i + 1)
        if (open != null) {
            if (c == open) open = null
            i++
            continue
        }
        if ((c == '"' || c == "'") && value.indexOf(c, i + 1) >= 0) {
            open = c
            i++
            continue
        }
        int e = i + flag.length()
        if (value.startsWith(flag, i) &&
                (i == 0 || Character.isWhitespace(value.charAt(i - 1))) &&
                (e == value.length() || Character.isWhitespace(value.charAt(e)))) {
            int from = i, to = e
            if (i > 0) {
                from = i - 1
            } else {
                while (to < value.length() && Character.isWhitespace(value.charAt(to))) to++
            }
            spans << [from, to]
            i = e
            continue
        }
        i++
    }
    return spans
}

/** An argument written so that scanGoals gives back exactly `text`. */
def quoteArg(String text) {
    return '"' + text.replace("\\", "\\\\").replace('"', '\\"') + '"'
}

/**
 * The goals rebuilt from scanGoals' arguments: `replaced` maps an argument's index
 * to its new raw text, or to null to remove it with the whitespace before it
 * (after it, for the first argument). Everything else is kept as it is.
 */
def rebuildGoals(String goals, List args, Map replaced) {
    def removed = new boolean[goals.length()]
    replaced.each { n, raw ->
        if (raw != null) return
        def a = args[n]
        int from = n > 0 ? args[n - 1].end : a.start
        int to   = n > 0 ? a.end : (n + 1 < args.size() ? args[n + 1].start : goals.length())
        for (int i = from; i < to; i++) removed[i] = true
    }
    def out = new StringBuilder()
    int i = 0
    while (i < goals.length()) {
        int n = args.findIndexOf { it.start == i }
        if (n >= 0 && replaced[n] != null) {
            out.append(replaced[n])
            i = args[n].end
            continue
        }
        if (!removed[i]) out.append(goals.charAt(i))
        i++
    }
    return out.toString()
}

/**
 * rebuildGoals, checked: the result must split into exactly the intended
 * arguments, with texts[n] as the new text of each replaced argument. An edited
 * argument that would split differently is written fully quoted instead. If even
 * that fails, an IllegalStateException is thrown and the job is left unchanged.
 */
def applyArgs(String goals, List args, Map replaced, Map texts) {
    def want = []
    args.eachWithIndex { a, n ->
        if (!replaced.containsKey(n)) want << a.text
        else if (replaced[n] != null) want << texts[n]
    }
    def result = rebuildGoals(goals, args, replaced)
    if (scanGoals(result)*.text == want) return result
    def quoted = [:]
    replaced.each { n, raw -> quoted[n] = raw == null ? null : quoteArg(texts[n] as String) }
    result = rebuildGoals(goals, args, quoted)
    if (scanGoals(result)*.text == want) return result
    throw new IllegalStateException("Cannot change the release goals so that Jenkins splits them as intended; change them by hand: ${goals}")
}
// --- END goalsArgs ---

// --- BEGIN addToDarguments (unit-tested on its own) ---
/**
 * Release goals with `flag` added to the -Darguments value, which the release
 * plugin passes on to the forked release:perform build. The goals are read the
 * way Jenkins splits them (scanGoals), so a quoted option such as
 * "-Darguments=-Dx=one" or -Darguments=-Dx="a b" is one -Darguments argument.
 * Returns the goals unchanged when the flag is already a word of the value, and
 * appends -Darguments="flag" when no argument starts with -Darguments=.
 *
 * Where the flag goes:
 *   - the argument ends with a closing quote: inside it;
 *   - a plain value such as -Darguments=-DskipTests: the value is quoted, since
 *     it cannot hold a second word otherwise;
 *   - anything else, an escaped quote at the end for example: as a quoted part
 *     of its own right after the argument, which Jenkins joins to it.
 * The result is checked with scanGoals (applyArgs), so the other arguments never
 * change. Text is spliced in by position, never with replaceFirst, which would
 * read a "$" in the goals (for example -Dgpg.passphrase=$GPG_PASSPHRASE) as a
 * group reference.
 */
def addToDarguments(String goals, String flag) {
    goals = goals ?: ""
    String prefix = "-Darguments="
    def args = scanGoals(goals)
    int n = args.findIndexOf { it.text.startsWith(prefix) }
    if (n < 0) {
        // Close a quote the goals leave open, and drop a trailing backslash or a
        // lone opening quote at the end, which add nothing, so the new argument
        // stands on its own.
        String base = goals
        def last = args ? args[-1] : null
        if (goals.substring(last ? last.end : 0).trim()) base = goals.substring(0, last ? last.end : 0)
        if (last?.dangling) base = base.substring(0, base.length() - 1)
        if (last && last.quotes && last.quotes[-1][1] < 0) {
            int q = last.quotes[-1][0]
            base += goals.substring(q, q + 1)
        }
        String result = "${base} -Darguments=\"${flag}\"".toString().trim()
        if (scanGoals(result)*.text != args*.text + [prefix + flag]) {
            throw new IllegalStateException("Cannot add ${flag} to the release goals safely; add it by hand: ${goals}")
        }
        return result
    }
    def d = args[n]
    String value = d.text.substring(prefix.length())
    if (flagSpans(value, flag)) return goals
    String extra = (value.trim() ? " " : "") + flag
    String raw   = goals.substring(d.start, d.end)
    def last     = d.quotes ? d.quotes[-1] : null
    String edited
    if (last != null && last[1] == d.end - 1) {
        edited = raw.substring(0, raw.length() - 1) + extra + raw.substring(raw.length() - 1)
    } else if (!raw.contains('"') && !raw.contains("'") && !raw.contains("\\")) {
        edited = prefix + '"' + value + extra + '"'
    } else {
        String body = d.dangling ? raw.substring(0, raw.length() - 1) : raw
        edited = (last != null && last[1] < 0) ? body + extra : body + '"' + extra + '"'
    }
    return applyArgs(goals, args, [(n): edited], [(n): d.text + extra])
}
// --- END addToDarguments ---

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
 * Apply the configuration steps to a single Maven job.
 * Returns true if any change was made (or would be made in dry-run), false if
 * none was needed, or null if the job was skipped because of an error.
 */
def updateJob(job, boolean dryRun, String settingsFileId, Result runPostStepsIf, List oldSnapshotUrls, String newSnapshotUrl) {
    def wrappers   = job.getBuildWrappersList()
    def m2Release  = wrappers.find { it instanceof M2ReleaseBuildWrapper }

    if (!m2Release) {
        println "  ⏭️  No M2ReleaseBuildWrapper found — skipping."
        return false
    }

    // Bind only a settings file this job can actually use. A file the job cannot
    // see shows as "please select" in the job config and breaks the build.
    if (!configFileVisibleFrom(job, settingsFileId)) {
        println "  ❌ Settings file '${settingsFileId}' is not visible from this job: it is neither global"
        println "     nor stored on one of this job's folders. Skipping the job; nothing changed."
        return null
    }

    def changed = false

    // ------------------------------------------------------------------
    // 1. Credentials Binding — UsernamePassword: CENTRAL_TOKEN_USERNAME /
    //    CENTRAL_TOKEN_PASSWORD  (credential id: maven-central-token)
    // ------------------------------------------------------------------
    def credWrapper = wrappers.find { it instanceof SecretBuildWrapper }
    def targetCredId   = "maven-central-token"
    def targetUserVar  = "CENTRAL_TOKEN_USERNAME"
    def targetPassVar  = "CENTRAL_TOKEN_PASSWORD"

    if (credWrapper) {
        def bindings = credWrapper.getBindings()
        def existingBinding = bindings.find {
            it instanceof UsernamePasswordMultiBinding &&
            it.credentialsId == targetCredId &&
            it.usernameVariable == targetUserVar &&
            it.passwordVariable == targetPassVar
        }
        if (!existingBinding) {
            println "  ➕ [1] Adding UsernamePassword binding (${targetUserVar}/${targetPassVar}) to existing SecretBuildWrapper."
            if (!dryRun) {
                bindings.add(new UsernamePasswordMultiBinding(targetUserVar, targetPassVar, targetCredId))
            }
            changed = true
        } else {
            println "  ✅ [1] UsernamePassword binding already present."
        }
    } else {
        println "  ➕ [1] Creating new SecretBuildWrapper with UsernamePassword binding (${targetUserVar}/${targetPassVar})."
        if (!dryRun) {
            def newBinding = new UsernamePasswordMultiBinding(targetUserVar, targetPassVar, targetCredId)
            def newWrapper = new SecretBuildWrapper([newBinding])
            wrappers.add(newWrapper)
        }
        changed = true
    }

    // ------------------------------------------------------------------
    // 2. Config File Provider — bind the settings file (SETTINGS_FILE_ID)
    //    to CENTRAL_SETTINGS_XML exactly once. A binding to any other file
    //    ID (for example the "<file_id>" placeholder from an earlier run)
    //    is switched to the right file, and extra bindings are removed.
    // ------------------------------------------------------------------
    def cfgFileId  = settingsFileId
    def cfgFileVar = "CENTRAL_SETTINGS_XML"

    def cfgWrappers = wrappers.findAll { it instanceof ConfigFileBuildWrapper }
    def bindingActions = normalizeFileBinding(cfgWrappers.collect { it.getManagedFiles() }, cfgFileId, cfgFileVar, dryRun,
            { String id, String target, String variable -> new ManagedFile(id, target, variable) })

    if (bindingActions == null) {
        if (cfgWrappers) {
            println "  ➕ [2] Adding managed config file '${cfgFileId}' → \$${cfgFileVar} to existing ConfigFileBuildWrapper."
            if (!dryRun) {
                cfgWrappers[0].getManagedFiles().add(new ManagedFile(cfgFileId, "", cfgFileVar))
            }
        } else {
            println "  ➕ [2] Creating new ConfigFileBuildWrapper with managed file '${cfgFileId}' → \$${cfgFileVar}."
            if (!dryRun) {
                wrappers.add(new ConfigFileBuildWrapper([new ManagedFile(cfgFileId, "", cfgFileVar)]))
            }
        }
        changed = true
    } else if (bindingActions.isEmpty()) {
        println "  ✅ [2] Config file '${cfgFileId}' already bound to \$${cfgFileVar}."
    } else {
        bindingActions.each { println "  🛠️  [2] \$${cfgFileVar}: ${it}" }
        changed = true
    }

    // ------------------------------------------------------------------
    // 3. EnvInject — add CENTRAL_PUBLISHING_TYPE=USER_MANAGED to the
    //    Properties Content of the EnvInjectBuildWrapper.
    // ------------------------------------------------------------------
    def envKey   = "CENTRAL_PUBLISHING_TYPE"
    def envValue = "USER_MANAGED"
    def envLine  = "${envKey}=${envValue}"

    def envWrapper = wrappers.find { it instanceof EnvInjectBuildWrapper }
    if (envWrapper) {
        def info    = envWrapper.getInfo()
        def content = info?.getPropertiesContent() ?: ""
        // Check if the key is already set (to any value)
        def alreadySet = content.split(/[\r\n]+/).any { it.trim().startsWith("${envKey}=") }
        if (!alreadySet) {
            println "  ➕ [3] Adding '${envLine}' to EnvInject Properties Content."
            if (!dryRun) {
                // replaceAll, not stripTrailing(): that needs Java 11
                def newContent = content ? "${content.replaceAll(/\s+$/, "")}\n${envLine}" : envLine
                setEnvInjectContent(info, newContent)
            }
            changed = true
        } else {
            println "  ✅ [3] '${envKey}' already present in EnvInject Properties Content."
        }
    } else {
        println "  ➕ [3] Creating new EnvInjectBuildWrapper with '${envLine}'."
        if (!dryRun) {
            def info = new EnvInjectJobPropertyInfo("", envLine, "", "", "", false)
            def newWrapper = new EnvInjectBuildWrapper(info)
            wrappers.add(newWrapper)
        }
        changed = true
    }

    // ------------------------------------------------------------------
    // 4. M2ReleaseBuildWrapper — ensure -Dmaven.deploy.skip=true is
    //    present inside the -Darguments="..." block of Goals and Options.
    //
    //    getReleaseGoals() exists but there is no public setReleaseGoals()
    //    in this plugin version, so we write the field via reflection.
    // ------------------------------------------------------------------
    def skipFlag = "-Dmaven.deploy.skip=true"

    // Helper: find a declared field by name walking up the class hierarchy
    def findField = { Class cls, String fieldName ->
        while (cls != null) {
            try { return cls.getDeclaredField(fieldName) } catch (NoSuchFieldException e) {}
            cls = cls.getSuperclass()
        }
        return null
    }

    def releaseGoalsField = findField(m2Release.getClass(), "releaseGoals")
    if (releaseGoalsField == null) {
        // Fallback: print all fields so we can identify the correct name
        println "  ⚠️  [4] Cannot find field 'releaseGoals' via reflection — skipping goals update."
        def allFields = []
        def cls = m2Release.getClass()
        while (cls != null) { allFields.addAll(cls.getDeclaredFields()*.name); cls = cls.getSuperclass() }
        println "       Declared fields: ${allFields.sort()}"
    } else {
        releaseGoalsField.setAccessible(true)
        def goals    = (releaseGoalsField.get(m2Release) ?: "") as String
        def newGoals = addToDarguments(goals, skipFlag)

        if (newGoals == goals) {
            println "  ✅ [4] '${skipFlag}' already present in -Darguments."
        } else {
            if (scanGoals(goals).any { it.text.startsWith("-Darguments=") }) {
                println "  🛠️  [4] Updating -Darguments in Goals and Options:"
            } else {
                println "  ➕ [4] No -Darguments found. Appending to Goals and Options:"
            }
            println "       Old: ${goals}"
            println "       New: ${newGoals}"
            if (!dryRun) {
                releaseGoalsField.set(m2Release, newGoals)
            }
            changed = true
        }
    }

    // ------------------------------------------------------------------
    // 4b. M2ReleaseBuildWrapper — ensure "Use Nexus3 Upload" is enabled.
    //
    //    No public getter/setter exists in this plugin version; write the
    //    boolean field directly via reflection.
    //    Common field names: useNexus3, nexus3Upload, useNexus3Upload
    // ------------------------------------------------------------------
    def nexus3FieldNames = ["useNexus3", "nexus3Upload", "useNexus3Upload"]
    def nexus3Field = nexus3FieldNames.findResult { findField(m2Release.getClass(), it) }

    if (nexus3Field == null) {
        println "  ⚠️  [4b] Cannot find Nexus3 boolean field via reflection — skipping."
        def allFields = []
        def cls = m2Release.getClass()
        while (cls != null) { allFields.addAll(cls.getDeclaredFields()*.name); cls = cls.getSuperclass() }
        println "        Declared fields: ${allFields.sort()}"
    } else {
        nexus3Field.setAccessible(true)
        def currentValue = nexus3Field.get(m2Release)
        if (!currentValue) {
            println "  ➕ [4b] Enabling 'Use Nexus3 Upload' (field: ${nexus3Field.name}) on M2ReleaseBuildWrapper."
            if (!dryRun) {
                nexus3Field.set(m2Release, true)
            }
            changed = true
        } else {
            println "  ✅ [4b] 'Use Nexus3 Upload' is already enabled (field: ${nexus3Field.name})."
        }
    }

    // ------------------------------------------------------------------
    // 5 & 6. Post-build Steps — ensure a Nexus upload step and
    //        maven-central-sh are present, the Nexus step first.
    //
    //    Any of NEXUS_STEP_IDS counts as the Nexus upload step: MI jobs use
    //    nexus-sh-mi, and adding nexus-sh next to it would upload twice.
    //
    //    ScriptBuildStep constructor varies by plugin version; use
    //    reflection to pick the right one at runtime.
    // ------------------------------------------------------------------
    def NEXUS_STEP_IDS = ["nexus-sh", "nexus-sh-mi"]
    def isNexusStep    = { it instanceof ScriptBuildStep && it.buildStepId in NEXUS_STEP_IDS }
    def isCentralStep  = { it instanceof ScriptBuildStep && it.buildStepId == "maven-central-sh" }
    def postSteps      = job.getPostbuilders()

    // Helper: build a ScriptBuildStep for a given scriptId via reflection.
    // Returns the step instance, or null and prints a warning if no suitable
    // constructor is found.
    def printedConstructors = false
    def buildScriptStep = { scriptId, stepNum ->
        def ctors = ScriptBuildStep.class.getConstructors()
        def ctor  = ctors.find { it.parameterTypes.length == 1 && it.parameterTypes[0] == String }
                  ?: ctors.find { it.parameterTypes.length == 2 && it.parameterTypes[0] == String }
                  ?: ctors.find { it.parameterTypes.length > 0  && it.parameterTypes[0] == String }
        if (ctor == null) {
            if (!printedConstructors) {
                println "  ⚠️  [${stepNum}] No suitable ScriptBuildStep constructor found."
                println "       Available constructors:"
                ctors.each { println "         ${it}" }
                printedConstructors = true
            }
            return null
        }
        def args = ctor.parameterTypes.collect { type ->
            if (type == String)                              return scriptId
            if (type == boolean || type == Boolean)          return false
            if (type == List || type.isAssignableFrom(ArrayList)) return []
            return null
        }
        return ctor.newInstance(args as Object[])
    }

    // --- 5: ensure a Nexus upload step is present ---
    def nexusSteps = postSteps.findAll(isNexusStep)
    if (nexusSteps.isEmpty()) {
        println "  ➕ [5] Adding post-build ScriptBuildStep id='nexus-sh'."
        if (!dryRun) {
            def step = buildScriptStep("nexus-sh", 5)
            if (step) postSteps.add(step)
        }
        changed = true
    } else {
        println "  ✅ [5] Nexus upload step '${nexusSteps[0].buildStepId}' already present."
        if (nexusSteps.size() > 1) {
            // Not removed automatically: only the job owner knows which one is intended.
            println "  ⚠️  [5] ${nexusSteps.size()} Nexus upload steps (${nexusSteps*.buildStepId.join(', ')}): the release"
            println "       would be uploaded more than once. Remove the one this job should not use."
        }
    }

    // --- 6: ensure maven-central-sh is present ---
    if (!postSteps.find(isCentralStep)) {
        println "  ➕ [6] Adding post-build ScriptBuildStep id='maven-central-sh'."
        if (!dryRun) {
            def step = buildScriptStep("maven-central-sh", 6)
            if (step) postSteps.add(step)
        }
        changed = true
    } else {
        println "  ✅ [6] Post-build script 'maven-central-sh' already present."
    }

    // --- 6b: enforce order — the Nexus step must precede maven-central-sh ---
    def nexusStep   = postSteps.find(isNexusStep)
    def centralStep = postSteps.find(isCentralStep)
    if (nexusStep && centralStep) {
        def nexusIdx   = postSteps.indexOf(nexusStep)
        def centralIdx = postSteps.indexOf(centralStep)
        if (nexusIdx > centralIdx) {
            println "  🔀 [6b] Post-build scripts are in wrong order (maven-central-sh before ${nexusStep.buildStepId}). Reordering."
            if (!dryRun) {
                postSteps.remove(nexusStep)
                postSteps.remove(centralStep)
                postSteps.add(nexusStep)
                postSteps.add(centralStep)
            }
            changed = true
        } else {
            println "  ✅ [6b] Post-build script order is correct (${nexusStep.buildStepId} before maven-central-sh)."
        }
    }

    // ------------------------------------------------------------------
    // 7. Run post-build steps only when the build succeeds.
    //
    //    Maven projects default to "Run regardless of build result", which
    //    uploads and publishes a release whose build failed (for example,
    //    when release:prepare cannot push to Git).
    // ------------------------------------------------------------------
    def describeRunIf = { Result r ->
        r == Result.SUCCESS  ? "only if build succeeds" :
        r == Result.UNSTABLE ? "only if build succeeds or is unstable" :
                               "regardless of build result"
    }
    if (job.respondsTo("getRunPostStepsIfResult") && job.respondsTo("setRunPostStepsIfResult")) {
        def currentRunIf = job.getRunPostStepsIfResult()
        if (currentRunIf != runPostStepsIf) {
            println "  ➕ [7] Post-build steps run ${describeRunIf(currentRunIf)}; changing to: run ${describeRunIf(runPostStepsIf)}."
            if (!dryRun) {
                job.setRunPostStepsIfResult(runPostStepsIf)
            }
            changed = true
        } else {
            println "  ✅ [7] Post-build steps already run ${describeRunIf(currentRunIf)}."
        }
    } else {
        println "  ⚠️  [7] This job type has no post-step run condition (${job.getClass().simpleName}) — skipped."
    }

    // ------------------------------------------------------------------
    // 8. "Deploy artifacts to Maven repository" — snapshot repository URL
    //    from any of OLD_SNAPSHOT_REPO_URLS to NEW_SNAPSHOT_REPO_URL.
    //
    //    RedeployPublisher's fields are final, so the step is replaced by a
    //    copy with the new URL and the same repository ID, unique-versions,
    //    deploy-if-unstable and release-variable settings.
    // ------------------------------------------------------------------
    def publishers = job.respondsTo("getPublishersList") ? job.getPublishersList() : null
    def deployers  = publishers ? publishers.findAll { it.getClass().name == "hudson.maven.RedeployPublisher" } : []
    if (deployers.isEmpty()) {
        println "  ✅ [8] No 'Deploy artifacts to Maven repository' step."
    }
    deployers.each { p ->
        if (sameRepoUrl(p.url, newSnapshotUrl)) {
            println "  ✅ [8] Snapshot repository URL already '${p.url}'."
        } else if (oldSnapshotUrls.any { sameRepoUrl(p.url, it as String) }) {
            def url = newSnapshotUrl.trim()
            println "  🛠️  [8] Snapshot repository URL: '${p.url}' → '${url}' (repository ID '${p.id}' kept)."
            if (!dryRun) {
                publishers.replace(p, p.getClass().newInstance(p.id, url, p.uniqueVersion, p.evenIfUnstable, p.releaseEnvVar))
            }
            changed = true
        } else if (p.url?.contains("/content/repositories/snapshots") || p.url?.contains("/nexus/repositories/snapshots")) {
            // An old snapshot URL in an unexpected form (another host, port or spelling)
            println "  ⚠️  [8] Repository URL '${p.url}' looks like an old snapshot URL but is not in OLD_SNAPSHOT_REPO_URLS — left unchanged."
        } else {
            println "  ✅ [8] Repository URL '${p.url}' is not a snapshot URL to move — left unchanged."
        }
    }

    return changed
}

// ============================================================
// === MAIN
// ============================================================

def jenkins = Jenkins.get()

def jobsToProcess = []
def folderReport  = []   // header lines describing the folders in folder mode

// All build jobs, excluding MavenModule sub-modules (they are not top-level
// jobs and have no getBuildWrappersList).
def buildJobs = { jenkins.getAllItems(hudson.model.AbstractProject).findAll { !(it instanceof hudson.maven.MavenModule) } }

def isFolder = { String path -> jenkins.getItemByFullName(path) instanceof AbstractFolder }

// Why a FOLDER_PATHS entry is unusable, with folders of a similar name
// (paths are case-sensitive).
def describeBadFolder = { String path ->
    def item = jenkins.getItemByFullName(path)
    def msg  = item == null ? "Folder not found: '${path}'" : "'${path}' is not a folder (type: ${item.getClass().simpleName})"
    def name = path.tokenize("/").last().toLowerCase()
    def similar = jenkins.getAllItems(AbstractFolder)*.fullName.findAll {
        it != path && (it.toLowerCase() == path.toLowerCase() || it.tokenize("/").last().toLowerCase() == name)
    }
    if (similar) msg += " — did you mean ${similar.collect { "'${it}'" }.join(", ")}?"
    return msg.toString()
}

// true or false, or null when the job type has no build wrappers.
def hasM2Release = { job ->
    try {
        return job.getBuildWrappersList().any { it instanceof M2ReleaseBuildWrapper }
    } catch (e) {
        return null
    }
}

def jobLine = { job ->
    def release = hasM2Release(job)
    def marker  = release == null ? " [unsupported]" : release ? " [M2Release]" : ""
    if (isExcluded(job, EXCLUDED_FOLDERS)) marker += " [excluded]"
    if (isDisabledJob(job)) marker += " [disabled]"
    return "  ${job.getFullName()}  (${job.getClass().simpleName})${marker}".toString()
}

if (MODE == "single") {
    def job = jenkins.getItemByFullName(SINGLE_JOB_NAME)
    if (job == null) {
        // Attempt a case-insensitive search and print candidates to help diagnose
        println "❌ Job not found: '${SINGLE_JOB_NAME}'"
        println "   Tip: job names are case-sensitive. Searching for close matches..."
        def lowerTarget = SINGLE_JOB_NAME.toLowerCase()
        jenkins.getAllItems(hudson.model.AbstractProject).each { candidate ->
            if (candidate.getFullName().toLowerCase().contains(lowerTarget.tokenize('/').last())) {
                println "   Candidate: '${candidate.getFullName()}'"
            }
        }
        println "   Run MODE=\"list\" with FOLDER_PATHS = [] to print all available job paths."
        return
    }
    if (!(job instanceof hudson.model.AbstractProject)) {
        println "❌ '${SINGLE_JOB_NAME}' is not a build job (type: ${job.getClass().simpleName}). It may be a Pipeline or folder."
        return
    }
    jobsToProcess << job

} else if (MODE == "folder") {
    def found = collectFolderJobs(FOLDER_PATHS, buildJobs(), isFolder)

    if (found.invalid) {
        println "❌ FOLDER_PATHS has an entry that is empty or only \"/\": ${found.invalid.collect { "'${it}'" }.join(', ')}."
        println "   Remove it. Nothing changed."
        return
    }
    if (found.folders.isEmpty()) {
        println "❌ FOLDER_PATHS is empty. List at least one folder, e.g. [\"my-folder\"]."
        return
    }
    // Stop on any bad path: a typo would otherwise leave that folder's jobs
    // silently unprocessed.
    if (found.missing) {
        found.missing.each { println "❌ ${describeBadFolder(it)}" }
        println "   Folder paths are case-sensitive. Nothing changed."
        println "   Run MODE=\"list\" with FOLDER_PATHS = [] to print every folder that holds release jobs."
        return
    }

    found.folders.each { path ->
        if (found.nested.containsKey(path)) {
            folderReport << "  ${path}  — inside '${found.nested[path]}', its jobs are already included".toString()
        } else if (found.counts[path] == 0) {
            folderReport << "  ${path}  — ⚠️ no build jobs".toString()
        } else if (EXCLUDED_FOLDERS.any { path == it || path.startsWith(it + "/") }) {
            folderReport << "  ${path}  — ${found.counts[path]} job(s), all skipped: covered by EXCLUDED_FOLDERS".toString()
        } else {
            folderReport << "  ${path}  — ${found.counts[path]} job(s)".toString()
        }
    }
    jobsToProcess.addAll(found.jobs)
    if (jobsToProcess.isEmpty()) {
        println "⚠️  No build jobs found under:"
        folderReport.each { println it }
        println "   Run MODE=\"list\" to see the jobs under FOLDER_PATHS."
        return
    }

} else if (MODE == "list") {
    // ── Diagnostic mode: changes nothing ─────────────────────────────
    // With folders in FOLDER_PATHS: lists the jobs under each of them, the
    // same jobs MODE="folder" would process, and flags paths that are not
    // folders. With FOLDER_PATHS = []: lists every job (paths for
    // SINGLE_JOB_NAME), then every folder that holds release jobs (paths
    // for FOLDER_PATHS).
    def allJobs = buildJobs()
    def found   = collectFolderJobs(FOLDER_PATHS, allJobs, isFolder)

    if (found.invalid) {
        println "❌ FOLDER_PATHS has an entry that is empty or only \"/\": ${found.invalid.collect { "'${it}'" }.join(', ')}."
        println "   Remove it, or set FOLDER_PATHS = [] to list every job."
        return
    }
    if (found.folders) {
        println "Jobs under FOLDER_PATHS (what MODE=\"folder\" would process):"
        int total = 0, releases = 0, excluded = 0, disabled = 0, toCheck = 0
        found.folders.each { path ->
            println ""
            if (path in found.missing) {
                println "❌ ${describeBadFolder(path)}"
            } else if (found.nested.containsKey(path)) {
                println "📁 ${path}  — inside '${found.nested[path]}', its jobs are listed there"
            } else {
                def jobs = found.jobs.findAll { it.getFullName().startsWith(path + "/") }
                def rel  = jobs.count { hasM2Release(it) }
                def exc  = jobs.count { isExcluded(it, EXCLUDED_FOLDERS) }
                def dis  = jobs.count { isDisabledJob(it) }
                println "📁 ${path}  — ${jobs.size()} job(s): ${rel} M2Release, ${exc} excluded, ${dis} disabled"
                if (jobs.isEmpty()) println "  ⚠️ no build jobs"
                jobs.each { println jobLine(it) }
                total    += jobs.size()
                releases += rel
                excluded += exc
                disabled += dis
                toCheck  += jobs.count {
                    hasM2Release(it) && !isExcluded(it, EXCLUDED_FOLDERS) && !(SKIP_DISABLED_JOBS && isDisabledJob(it))
                }
            }
        }
        println ""
        println "Total: ${total} job(s): ${releases} M2Release, ${excluded} excluded, ${disabled} disabled."
        if (found.missing) {
            println "❌ ${found.missing.size()} path(s) in FOLDER_PATHS are not folders: MODE=\"folder\" stops until they are fixed."
            println "   Set FOLDER_PATHS = [] and run again to list every folder that holds release jobs."
        } else {
            println "MODE=\"folder\" would update the ${toCheck} M2Release job(s) that are not excluded" +
                    (SKIP_DISABLED_JOBS ? " or disabled." : " (disabled jobs included: SKIP_DISABLED_JOBS = false).")
        }
        return
    }

    def folderCounts = [:]   // folder full name → [jobs: n, release: n]
    jenkins.getAllItems(AbstractFolder).each { folderCounts[it.fullName] = [jobs: 0, release: 0] }

    println "All jobs visible to this script:"
    allJobs.each { job ->
        println jobLine(job)

        // Count the job in every folder above it.
        def isRelease = hasM2Release(job)
        def parts = job.getFullName().tokenize("/")
        for (int i = 1; i < parts.size(); i++) {
            def counts = folderCounts[parts[0..<i].join("/")]
            if (counts == null) continue
            counts.jobs++
            if (isRelease) counts.release++
        }
    }

    def releaseFolders = folderCounts.findAll { it.value.release > 0 }.sort { it.key }
    def isExcludedFolder = { String path -> EXCLUDED_FOLDERS.any { path == it || path.startsWith(it + "/") } }
    println ""
    if (releaseFolders) {
        println "Folders that hold M2Release jobs (paths for FOLDER_PATHS):"
        releaseFolders.each { path, counts ->
            def marker = isExcludedFolder(path) ? " [excluded]" : ""
            println "  ${path}  (${counts.release} M2Release of ${counts.jobs} job(s), nested folders included)${marker}"
        }

        // A folder inside another listed folder is already covered by it.
        def outermost = releaseFolders.keySet().findAll { path ->
            !releaseFolders.keySet().any { path.startsWith(it + "/") }
        }
        def toPaste = outermost.findAll { !isExcludedFolder(it) }
        println ""
        println "To update all of them, paste this into the script (outermost folders only,"
        println "EXCLUDED_FOLDERS left out), then remove the ones you do not want:"
        println "def FOLDER_PATHS = ["
        toPaste.each { println "    \"${it}\"," }
        println "]"
    } else {
        println "No folder holds an M2Release job."
    }
    return

} else {
    println "❌ Unknown MODE '${MODE}'. Use 'single', 'folder', or 'list'."
    return
}

// Refuse to bind a settings file that does not exist: that is what leaves jobs
// with a "please select" config file entry.
if (!SETTINGS_FILE_ID?.trim() || SETTINGS_FILE_ID.trim() == "<file_id>") {
    println "❌ SETTINGS_FILE_ID is not set. Set it to the ID of the managed Maven settings.xml"
    println "   (Manage Jenkins → Managed files) before running. Nothing changed."
    return
}
def settingsFileHome = configFileHome(SETTINGS_FILE_ID)
if (!settingsFileHome) {
    println "❌ No managed config file has the ID '${SETTINGS_FILE_ID}' (checked global and all folders)."
    println "   Check SETTINGS_FILE_ID. Nothing changed."
    return
}

// A blank entry would match a deploy step that has no URL at all, so every entry must be set.
if (!(OLD_SNAPSHOT_REPO_URLS instanceof Collection) || OLD_SNAPSHOT_REPO_URLS.isEmpty() ||
        OLD_SNAPSHOT_REPO_URLS.any { !it?.toString()?.trim() } || !NEW_SNAPSHOT_REPO_URL?.trim()) {
    println "❌ OLD_SNAPSHOT_REPO_URLS (a list with no empty entries) and NEW_SNAPSHOT_REPO_URL must both be set (step 8). Nothing changed."
    return
}

println "=" * 70
println "Mode         : ${MODE}"
println "Dry-run      : ${DRY_RUN}"
println "Disabled jobs: ${SKIP_DISABLED_JOBS ? 'skipped' : 'updated too (SKIP_DISABLED_JOBS = false)'}"
println "Settings file: ${SETTINGS_FILE_ID} (${settingsFileHome})"
println "Snapshot URL : ${OLD_SNAPSHOT_REPO_URLS.join(', ')} → ${NEW_SNAPSHOT_REPO_URL}"
if (folderReport) {
    println "Folders      :"
    folderReport.each { println it }
}
println "Jobs found   : ${jobsToProcess.size()}"
println "=" * 70

int updatedCount  = 0
int skippedCount  = 0
int disabledCount = 0
int errorCount    = 0
int saveFailCount = 0   // errors raised by the save itself: the job may already be saved

jobsToProcess.each { job ->
    if (isExcluded(job, EXCLUDED_FOLDERS)) {
        println "\n🚫 Skipping excluded job: ${job.fullName}"
        skippedCount++
        return
    }
    if (SKIP_DISABLED_JOBS && isDisabledJob(job)) {
        println "\n⏸️  Skipping disabled job: ${job.fullName}"
        disabledCount++
        return
    }

    println "\n🔍 Processing: ${job.fullName}"

    // Save each job once, at the end. Without this, Jenkins saves the job every
    // time a build wrapper or post-build step is added, so a failure partway
    // through would leave it half-updated on disk.
    def bulk = DRY_RUN ? null : new BulkChange(job)
    boolean saving = false
    try {
        def changed = updateJob(job, DRY_RUN, SETTINGS_FILE_ID, RUN_POST_STEPS_IF, OLD_SNAPSHOT_REPO_URLS, NEW_SNAPSHOT_REPO_URL)

        if (changed == null) {
            errorCount++
        } else if (changed) {
            if (!DRY_RUN) {
                saving = true
                bulk.commit()
                saving = false
                println "  💾 Changes saved."
            } else {
                println "  📝 [DRY-RUN] Changes would be applied."
            }
            updatedCount++
        } else {
            println "  🔸 No changes required."
            skippedCount++
        }
    } catch (Exception e) {
        println "  ❌ ERROR processing '${job.fullName}': ${e.getClass().simpleName}: ${e.getMessage()}"
        e.printStackTrace()
        errorCount++
        if (!DRY_RUN) {
            // The edits made before the failure are still in memory: drop them.
            bulk.abort()
            if (saving) {
                // Jenkins writes config.xml before the rest of save(), so an error
                // raised by the save does not mean nothing was written.
                saveFailCount++
                println "  ⚠️  The save itself failed, after Jenkins may already have written the job's config.xml."
                println "     This run's changes may be saved. Check the job's configuration."
            }
            try {
                job.doReload()
                println(saving ? "  ↩️  The job was reloaded from disk: it now holds whatever the save wrote."
                               : "  ↩️  Nothing saved: the job was reloaded from disk, unchanged by this run.")
            } catch (Exception reloadError) {
                println "  ⚠️  ${saving ? 'The save outcome is unknown' : 'Nothing saved'}, but reloading the job failed (${reloadError.getClass().simpleName}: ${reloadError.getMessage()})."
                println "     Its in-memory config may hold this run's edits while the file on disk does not. Reload it, with"
                println "     Jenkins.get().getItemByFullName('${job.fullName}').doReload() in the Script Console or by restarting"
                println "     Jenkins, and check its configuration before running this script again."
            }
        }
    } finally {
        bulk?.abort()   // does nothing after commit()
    }
}

println "\n" + "=" * 70
println "Summary: ${updatedCount} job(s) updated, ${skippedCount} skipped, ${disabledCount} disabled (not touched), ${errorCount} error(s)."
if (errorCount > 0) {
    println "⚠️  ${errorCount} job(s) failed — see ❌ lines above for details."
    if (saveFailCount > 0) {
        println "⚠️  ${saveFailCount} of them failed while saving: their changes may already be saved. Check those jobs."
    }
}
if (DRY_RUN) {
    println "⚠️  DRY_RUN=true — no changes were written. Set DRY_RUN=false to apply."
}
println "=" * 70
