#!/usr/bin/env groovy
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
//
// Jenkins Pipeline: Nexus Staging → Releases → Maven Central
//
// Workflow:
//   1. Find the components to promote in Nexus staging, either
//        - by release tag (NEXUS_TAG): the staged components carrying the tag
//          nexus3.sh attached to one release build's uploads, or
//        - by GROUP_ID + VERSION (+ optional ARTIFACT_ID).
//   2. When selecting by group and version, list the components and wait for
//      confirmation: other projects may share the same group and version.
//   3. Download their artifacts from staging (Maven repo layout).
//   4. Move exactly those components from staging → releases, one at a time;
//      if a move fails, the ones already moved go back to staging.
//   5. Publish to Maven Central via maven-central.sh.
//
// Required Jenkins credentials:
//   nexus-deployer-credentials   : Username/Password  – Nexus user with staging move rights
//   maven-central-token          : Username/Password  – Central Publisher Portal token
//   central-settings-xml         : Config File        – settings.xml with gpg.homedir etc.
// -------------------------------------------------------------------------------------

pipeline {

    agent { label 'TEST_PRODUCT_FOCAL_ECS' }

    parameters {
        string(
            name: 'NEXUS_TAG',
            defaultValue: '',
            description: '''Nexus tag of the release build to promote. nexus3.sh prints it at the end of the release
build log ("Nexus release tag: ..."). When set, the staged components carrying this tag are promoted
and GROUP_ID, ARTIFACT_ID, VERSION and GROUP_ID_EXACT are ignored. Check that build log first: it
warns about components that failed to upload or could not be tagged, which the tag does not cover.
Leave blank to select by GROUP_ID and VERSION instead.''',
            trim: true
        )
        string(
            name: 'GROUP_ID',
            defaultValue: '',
            description: 'Maven Group ID of the artifact to promote (e.g. com.wso2.test). Required unless NEXUS_TAG is set.',
            trim: true
        )
        string(
            name: 'ARTIFACT_ID',
            defaultValue: '',
            description: 'Maven Artifact ID to promote (e.g. mytest). Leave blank to promote ALL artifacts under GROUP_ID + VERSION.',
            trim: true
        )
        string(
            name: 'VERSION',
            defaultValue: '',
            description: 'Release version to promote (e.g. 1.0.0). Required unless NEXUS_TAG is set.',
            trim: true
        )
        booleanParam(
            name: 'GROUP_ID_EXACT',
            defaultValue: true,
            description: '''true  : Match GROUP_ID exactly (default).
false : Also match sub-groups of GROUP_ID — use this when artifacts live under sub-groups
        (e.g. org.wso2.carbon.identity.* when GROUP_ID = org.wso2.carbon.identity).'''
        )
        choice(
            name: 'CENTRAL_PUBLISHING_TYPE',
            choices: ['USER_MANAGED', 'AUTOMATIC'],
            description: '''USER_MANAGED : Upload + validate then stop — admin publishes/drops manually on central.sonatype.com/publishing/deployments.
AUTOMATIC    : Upload + validate + auto-publish immediately.'''
        )
        string(
            name: 'NEXUS_URL',
            defaultValue: 'https://maven.wso2.org/nexus',
            description: 'Nexus base URL (no trailing slash)',
            trim: true
        )
        string(
            name: 'NEXUS_STAGING_REPO',
            defaultValue: 'staging',
            description: 'Source staging repository name in Nexus',
            trim: true
        )
        string(
            name: 'NEXUS_RELEASES_REPO',
            defaultValue: 'releases',
            description: 'Target releases repository name in Nexus',
            trim: true
        )
    }

    environment {
        // Flags read by maven-central.sh
        IS_M2RELEASEBUILD        = 'true'
        CLOSE_NEXUS_STAGE        = 'true'
        MVN_RELEASE_VERSION      = "${params.VERSION}"
        M2RELEASE_GROUP_ID       = "${params.GROUP_ID}"
        ARTIFACT_ID              = "${params.ARTIFACT_ID}"
        CENTRAL_PUBLISHING_TYPE  = "${params.CENTRAL_PUBLISHING_TYPE}"
    }

    stages {

        // ----------------------------------------------------------------
        // 1. Validate inputs
        // ----------------------------------------------------------------
        stage('Validate Parameters') {
            steps {
                script {
                    def tag = params.NEXUS_TAG?.trim()
                    if (tag) {
                        if (params.GROUP_ID?.trim() || params.ARTIFACT_ID?.trim() || params.VERSION?.trim()) {
                            echo "ℹ️  NEXUS_TAG is set — GROUP_ID, ARTIFACT_ID, VERSION and GROUP_ID_EXACT are ignored."
                        }
                    } else {
                        if (!params.GROUP_ID?.trim()) {
                            error "GROUP_ID parameter is required when NEXUS_TAG is not set"
                        }
                        if (!params.VERSION?.trim()) {
                            error "VERSION parameter is required when NEXUS_TAG is not set"
                        }
                    }
                    def selection = tag
                        ? "release tag '${tag}'"
                        : "${params.GROUP_ID}:${params.ARTIFACT_ID ?: '*'}:${params.VERSION} (exact group=${params.GROUP_ID_EXACT})"
                    echo """
=============================================================
  Promoting to Maven Central
=============================================================
  Selection    : ${selection}
  Nexus URL    : ${params.NEXUS_URL}
  Staging repo : ${params.NEXUS_STAGING_REPO}
  Releases repo: ${params.NEXUS_RELEASES_REPO}
  Central type : ${params.CENTRAL_PUBLISHING_TYPE}
=============================================================
"""
                }
            }
        }

        // ----------------------------------------------------------------
        // 2. Find the components to promote in Nexus staging.
        //    Writes the selection to .promotion/ for the later stages:
        //      components.txt : group|name|version|tags
        //      assets.txt     : group|name|version|downloadUrl|fileName
        //      targets.txt    : group|version (one maven-central.sh run each)
        //      summary.txt    : one-line description for the confirmation prompt
        // ----------------------------------------------------------------
        stage('Find Components in Staging') {
            steps {
                withCredentials([
                    usernamePassword(
                        credentialsId: 'nexus-deployer-credentials',
                        usernameVariable: 'NEXUS_USER',
                        passwordVariable: 'NEXUS_PASSWORD'
                    )
                ]) {
                    script {
                        withEnv([
                            "NEXUS_BASE=${params.NEXUS_URL.replaceAll('/+$', '')}",
                            "SOURCE_REPO=${params.NEXUS_STAGING_REPO}",
                            "SEARCH_TAG=${params.NEXUS_TAG?.trim() ?: ''}",
                            "SEARCH_GROUP=${params.GROUP_ID?.trim() ?: ''}",
                            "SEARCH_NAME=${params.ARTIFACT_ID?.trim() ?: ''}",
                            "SEARCH_VERSION=${params.VERSION?.trim() ?: ''}",
                            "SEARCH_GROUP_EXACT=${params.GROUP_ID_EXACT}"
                        ]) {
                            sh '''
                                rm -rf .promotion && mkdir -p .promotion
                                python3 - <<'PYEOF'
import base64, json, os, sys, traceback
import urllib.parse, urllib.request

HASH_EXTENSIONS = ('.md5', '.sha1', '.sha256', '.sha512')

try:
    nexus_base  = os.environ['NEXUS_BASE']
    source_repo = os.environ['SOURCE_REPO']
    tag         = os.environ.get('SEARCH_TAG', '')
    group       = os.environ.get('SEARCH_GROUP', '')
    name        = os.environ.get('SEARCH_NAME', '')
    version     = os.environ.get('SEARCH_VERSION', '')
    group_exact = os.environ.get('SEARCH_GROUP_EXACT', 'true').lower() == 'true'

    credentials = base64.b64encode(
        f"{os.environ['NEXUS_USER']}:{os.environ['NEXUS_PASSWORD']}".encode()).decode()
    headers = {'Accept': 'application/json', 'Authorization': f'Basic {credentials}',
               'User-Agent': 'wso2-nexus-deployer'}

    query = {'repository': source_repo}
    if tag:
        query['tag'] = tag
    else:
        if group_exact:
            query['group'] = group
        else:
            # Keyword search; the results are narrowed to GROUP_ID and its sub-groups below.
            query['q'] = f'{group}*'
        query['version'] = version
        if name:
            query['name'] = name

    def search(criteria):
        items = []
        token = None
        while True:
            params = dict(criteria)
            if token:
                params['continuationToken'] = token
            url = f'{nexus_base}/service/rest/v1/search?' + urllib.parse.urlencode(params)
            print(f'[DEBUG] GET {url}', file=sys.stderr)
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers)) as resp:
                data = json.load(resp)
            items.extend(data.get('items', []))
            token = data.get('continuationToken')
            if not token:
                return items

    def key(c):
        return (c.get('group'), c.get('name'), c.get('version'))

    found = search(query)

    # Keep only components that match the parameters exactly. Nexus search can
    # match more than that (the keyword search looks at other fields too).
    def wanted(c):
        if tag:
            return tag in (c.get('tags') or [])
        g = c.get('group') or ''
        if group_exact:
            group_ok = g == group
        else:
            group_ok = g == group or g.startswith(group + '.')
        return (group_ok
                and c.get('version') == version
                and (not name or c.get('name') == name))

    selected = sorted((c for c in found if wanted(c)),
                      key=lambda c: (c['group'], c['name'], c['version']))
    ignored = [c for c in found if not wanted(c)]

    with open('.promotion/components.txt', 'w') as f:
        for c in selected:
            f.write('|'.join([c['group'], c['name'], c['version'],
                              ','.join(c.get('tags') or [])]) + '\\n')

    with open('.promotion/assets.txt', 'w') as f:
        for c in selected:
            for a in c.get('assets') or []:
                path = a.get('path') or ''
                url  = a.get('downloadUrl') or ''
                # Checksums are regenerated by maven-central.sh
                if not url or path.endswith(HASH_EXTENSIONS):
                    continue
                f.write('|'.join([c['group'], c['name'], c['version'],
                                  url, path.rsplit('/', 1)[-1]]) + '\\n')

    with open('.promotion/targets.txt', 'w') as f:
        for g, v in sorted({(c['group'], c['version']) for c in selected}):
            f.write(f'{g}|{v}\\n')

    tags     = sorted({t for c in selected for t in (c.get('tags') or [])})
    untagged = [c for c in selected if not c.get('tags')]

    summary = f'{len(selected)} component(s)'
    if not tag:
        summary += f' from {len(tags)} tagged release build(s)'
        if untagged:
            summary += f' plus {len(untagged)} untagged'
    with open('.promotion/summary.txt', 'w') as f:
        f.write(summary)

    print(f"Found {summary} in '{source_repo}':")
    for c in selected:
        label = ', '.join(c.get('tags') or []) or 'untagged'
        print(f"  • {c['group']}:{c['name']}:{c['version']}   [{label}]")
    for c in ignored:
        print(f"  (ignored: {c.get('group')}:{c.get('name')}:{c.get('version')} does not match the parameters)")

    if selected and not tag:
        if len(tags) > 1:
            print('')
            print(f'⚠️  These components come from {len(tags)} different release builds: {", ".join(tags)}')
            print('    Another project may share this group and version. Check the list before confirming.')
            print('    NEXUS_TAG=<tag> selects every staged component carrying that tag, not only those listed here.')
        elif len(tags) == 1 and not untagged:
            # NEXUS_TAG selects by tag membership, which can be wider than this
            # run's filters (ARTIFACT_ID, exact group). Say which it is.
            members = {key(c) for c in search({'repository': source_repo, 'tag': tags[0]})}
            listed  = {key(c) for c in selected}
            print('')
            if members == listed:
                print(f'ℹ️  These are exactly the components tagged {tags[0]} in {source_repo}.')
                print(f'    NEXUS_TAG={tags[0]} selects the same components without confirmation.')
            else:
                extra = len(members - listed)
                print(f'⚠️  NEXUS_TAG={tags[0]} would select {len(members)} component(s) in {source_repo}, '
                      f'{extra} of them not listed here.')
                print('    Promote by that tag only if those components should be promoted too.')
        if untagged:
            print('')
            print(f'ℹ️  {len(untagged)} component(s) have no release tag (uploaded before tagging was enabled,')
            print('    or tagging failed), so which build uploaded them cannot be checked.')

except Exception:
    traceback.print_exc(file=sys.stderr)
    sys.exit(1)
PYEOF
                            '''
                        }

                        def components = readFile('.promotion/components.txt').split('\n').findAll { it.trim() }
                        if (!components) {
                            if (params.NEXUS_TAG?.trim()) {
                                error "No components tagged '${params.NEXUS_TAG.trim()}' found in '${params.NEXUS_STAGING_REPO}'.\n" +
                                      "• Check the tag in the release build log (\"Nexus release tag: ...\").\n" +
                                      "• The release may already have been promoted."
                            }
                            def target = params.ARTIFACT_ID?.trim()
                                ? "${params.GROUP_ID}:${params.ARTIFACT_ID.trim()}:${params.VERSION}"
                                : "${params.GROUP_ID}:${params.VERSION}"
                            def searchMode = params.GROUP_ID_EXACT ? "exact group match" : "group prefix (${params.GROUP_ID}.*)"
                            error "No artifacts found in Nexus staging for ${target} " +
                                  "in repository '${params.NEXUS_STAGING_REPO}' using ${searchMode}.\n" +
                                  "• If artifacts are under sub-groups (e.g. org.wso2.carbon.identity.core), " +
                                  "re-run with GROUP_ID_EXACT=false.\n" +
                                  "• Check the [DEBUG] lines above for the actual API URL."
                        }
                    }
                }
            }
        }

        // ----------------------------------------------------------------
        // 3. Confirm the selection when it was made by group and version.
        //    In tag mode the tag (attached by one release build's nexus3.sh)
        //    picks the components, so no confirmation is needed.
        // ----------------------------------------------------------------
        stage('Confirm Promotion') {
            when { expression { !params.NEXUS_TAG?.trim() } }
            steps {
                script {
                    def summary = readFile('.promotion/summary.txt').trim()
                    timeout(time: 30, unit: 'MINUTES') {
                        input(
                            message: "Promote ${summary} from '${params.NEXUS_STAGING_REPO}' to " +
                                     "'${params.NEXUS_RELEASES_REPO}' and Maven Central? " +
                                     "Review the list in the 'Find Components in Staging' log first.",
                            ok: 'Promote'
                        )
                    }
                }
            }
        }

        // ----------------------------------------------------------------
        // 4. Download artifacts from Nexus staging into Maven repo layout
        //    BEFORE moving, so we always pull from the known source repo.
        // ----------------------------------------------------------------
        stage('Download Artifacts from Nexus') {
            steps {
                withCredentials([
                    usernamePassword(
                        credentialsId: 'nexus-deployer-credentials',
                        usernameVariable: 'NEXUS_USER',
                        passwordVariable: 'NEXUS_PASSWORD'
                    )
                ]) {
                    sh '''
                        set +x
                        set -eu
                        while IFS='|' read -r g n v url file; do
                            [ -n "$url" ] || continue
                            dir=".repository/$(printf '%s' "$g" | tr . /)/$n/$v"
                            mkdir -p "$dir"
                            echo "Downloading: $g:$n:$v -> $file"
                            curl -s -f -L -A wso2-nexus-deployer -u "$NEXUS_USER:$NEXUS_PASSWORD" -o "$dir/$file" "$url"
                        done < .promotion/assets.txt
                        echo "All artifacts downloaded:"
                        find .repository -type f | sort
                    '''
                }
            }
        }

        // ----------------------------------------------------------------
        // 5. Move from staging → releases in Nexus
        //    Done AFTER download so artifacts are already local.
        //
        //    One move call per component recorded in step 2
        //    (group + name + version, plus the tag in tag mode), so only the
        //    components listed and downloaded above move, never others that
        //    share the group and version or gained the tag later.
        //    If a move fails, the components already moved are moved back to
        //    staging so the release is never left split between repositories.
        // ----------------------------------------------------------------
        stage('Move Staging → Releases') {
            steps {
                withCredentials([
                    usernamePassword(
                        credentialsId: 'nexus-deployer-credentials',
                        usernameVariable: 'NEXUS_USER',
                        passwordVariable: 'NEXUS_PASSWORD'
                    )
                ]) {
                    script {
                        withEnv([
                            "NEXUS_BASE=${params.NEXUS_URL.replaceAll('/+$', '')}",
                            "SOURCE_REPO=${params.NEXUS_STAGING_REPO}",
                            "TARGET_REPO=${params.NEXUS_RELEASES_REPO}",
                            "MOVE_TAG=${params.NEXUS_TAG?.trim() ?: ''}"
                        ]) {
                            sh '''
                                python3 - <<'PYEOF'
import base64, os, sys, traceback
import urllib.error, urllib.parse, urllib.request

try:
    nexus_base  = os.environ['NEXUS_BASE']
    source_repo = os.environ['SOURCE_REPO']
    target_repo = os.environ['TARGET_REPO']
    tag         = os.environ.get('MOVE_TAG', '')

    credentials = base64.b64encode(
        f"{os.environ['NEXUS_USER']}:{os.environ['NEXUS_PASSWORD']}".encode()).decode()
    headers = {'Accept': 'application/json', 'Authorization': f'Basic {credentials}',
               'User-Agent': 'wso2-nexus-deployer'}

    def move(src, dst, criteria, label):
        """Returns (ok, detail). Never raises: an HTTP error or a transport failure
        (connection refused or reset, timeout, TLS error) is a failed move, so the
        caller can still roll back and report every component."""
        params = {'repository': src}
        params.update(criteria)
        url = (f'{nexus_base}/service/rest/v1/staging/move/{urllib.parse.quote(dst)}?'
               + urllib.parse.urlencode(params))
        req = urllib.request.Request(url, method='POST', headers=headers)
        try:
            with urllib.request.urlopen(req) as resp:
                status, body = resp.status, resp.read().decode('utf-8', 'replace')
            ok = 200 <= status < 300
            detail = f'HTTP {status} {body.strip()[:1000]}'
        except urllib.error.HTTPError as e:
            ok = False
            detail = f"HTTP {e.code} {e.read().decode('utf-8', 'replace').strip()[:1000]}"
        except Exception as e:
            ok = False
            detail = f'no response ({type(e).__name__}: {e})'
        print(f"  {'✅' if ok else '❌'} {label}: {detail}")
        return ok, detail

    # The components recorded (and downloaded) by 'Find Components in Staging'.
    components = []
    with open('.promotion/components.txt') as f:
        for line in f:
            line = line.rstrip('\\n')
            if line:
                components.append(line.split('|')[:3])

    # Move exactly the recorded components, one at a time. In tag mode the tag
    # is an extra filter: a component that gained the tag after discovery is
    # never moved, and one that lost it fails the move.
    print(f"📦 Moving {len(components)} component(s) from '{source_repo}' to '{target_repo}'"
          + (f" (tag {tag})" if tag else ''))
    moved = []
    failed = None
    failed_detail = ''
    for g, n, v in components:
        criteria = {'group': g, 'name': n, 'version': v}
        if tag:
            criteria['tag'] = tag
        ok, detail = move(source_repo, target_repo, criteria, f'{g}:{n}:{v}')
        if not ok:
            failed, failed_detail = f'{g}:{n}:{v}', detail
            break
        moved.append((g, n, v))

    if failed is None:
        print(f"✅ All {len(moved)} selected component(s) moved from '{source_repo}' to '{target_repo}'.")
    else:
        # A partial move would split the release: Maven Central publishing is
        # skipped, and a re-run (which searches staging) could not find the
        # components already moved. Put them back so a re-run starts clean.
        # Each move back is independent, so one failure does not stop the rest.
        print('')
        if moved:
            print(f"❌ Moving {failed} failed. Moving the {len(moved)} component(s) already moved "
                  f"back to '{source_repo}'...")
        else:
            print(f'❌ Moving {failed} failed.')
        stuck = []
        for g, n, v in reversed(moved):
            ok, _ = move(target_repo, source_repo, {'group': g, 'name': n, 'version': v},
                         f'{g}:{n}:{v} back to {source_repo}')
            if not ok:
                stuck.append(f'{g}:{n}:{v}')

        print('')
        print(f'Failed move: {failed}: {failed_detail}')
        if failed_detail.startswith('no response'):
            # Nexus may have completed this move before the connection failed. It
            # is not moved back automatically: releases might already have held
            # this version, and moving that copy out would be worse.
            print(f"⚠️  The request for {failed} got no response, so Nexus may or may not have moved it.")
            print(f"   Check whether it is in '{source_repo}' or '{target_repo}' before re-running this pipeline.")
        if stuck:
            print(f"❌ These components are still in '{target_repo}' and were NOT published to Maven Central:")
            for s in stuck:
                print(f'    • {s}')
            print(f"   Move them back to '{source_repo}' before re-running this pipeline:")
            print(f'   POST {nexus_base}/service/rest/v1/staging/move/{source_repo}'
                  f'?repository={target_repo}&group=<group>&name=<artifact>&version=<version>')
        elif moved:
            print(f"Every component this run moved is back in '{source_repo}'. Fix the cause above and re-run.")
        else:
            print('Nothing was moved. Fix the cause above and re-run.')
        sys.exit(1)

except Exception:
    traceback.print_exc(file=sys.stderr)
    sys.exit(1)
PYEOF
                            '''
                        }
                    }
                }
            }
        }

        // ----------------------------------------------------------------
        // 6. Publish to Maven Central via managed script
        //    One invocation of maven-central.sh per group + version selected
        //    above, except sub-groups already bundled with their parent group
        //    at the same version (so nothing is published twice). Each invocation:
        //      - sets M2RELEASE_GROUP_ID to the real (sub-)group
        //        (e.g. org.wso2.carbon.identity.saml.common) so find_artifacts
        //        scans the correct .repository sub-directory
        //      - sets MVN_RELEASE_VERSION to that group's version (needed when
        //        selecting by tag, where VERSION is not given)
        //      - sets ARTIFACT_ID to a non-empty value so maven-central.sh
        //        does not fall back to `mvn help:evaluate`
        //    All artifact IDs under that group are discovered automatically by
        //    collect_all_artifacts via recursive .pom file scanning.
        //    Groups not under a registered namespace are skipped by
        //    maven-central.sh and recorded in CENTRAL_SKIPPED_GROUPS.
        // ----------------------------------------------------------------
        stage('Publish to Maven Central') {
            steps {
                configFileProvider([
                    configFile(fileId: '<file_id>',  variable: 'CENTRAL_SETTINGS_XML'),
                    configFile(fileId: 'maven-central-sh',       variable: 'MAVEN_CENTRAL_SCRIPT')
                ]) {
                    withCredentials([
                        usernamePassword(
                            credentialsId: 'maven-central-token',
                            usernameVariable: 'CENTRAL_TOKEN_USERNAME',
                            passwordVariable: 'CENTRAL_TOKEN_PASSWORD'
                        )
                    ]) {
                        script {
                            // maven-central.sh appends each group it skips (namespace not
                            // registered on Maven Central) to this file.
                            def skippedFile = "${env.WORKSPACE}/.central-skipped-groups"

                            // One maven-central.sh run per line of targets.txt (group|version).
                            // maven-central.sh bundles everything under .repository/<group path>
                            // at that version, sub-groups included. A sub-group whose parent
                            // group was already published at the same version is therefore
                            // skipped: it went out in the parent's bundle. If the parent was
                            // skipped (namespace not registered), the sub-group runs on its own.
                            // ARTIFACT_ID is only a deployment-name label (last group segment);
                            // artifact IDs are discovered from the .pom files.
                            withEnv(["CENTRAL_SKIPPED_GROUPS_FILE=${skippedFile}"]) {
                                sh '''
                                    set +x
                                    set -eu
                                    rm -f "$CENTRAL_SKIPPED_GROUPS_FILE"
                                    touch "$CENTRAL_SKIPPED_GROUPS_FILE"
                                    published=""
                                    while IFS='|' read -r grp ver; do
                                        [ -n "$grp" ] || continue
                                        covered=""
                                        for p in $published; do
                                            if [ "${p#*|}" = "$ver" ]; then
                                                case "$grp" in "${p%|*}".*) covered="${p%|*}"; break ;; esac
                                            fi
                                        done
                                        if [ -n "$covered" ]; then
                                            echo "Skipping $grp:$ver: already published in the $covered:$ver bundle."
                                            continue
                                        fi
                                        echo "Publishing $grp:$ver to Maven Central..."
                                        M2RELEASE_GROUP_ID="$grp" MVN_RELEASE_VERSION="$ver" ARTIFACT_ID="${grp##*.}" bash "$MAVEN_CENTRAL_SCRIPT" < /dev/null
                                        if ! grep -qxF "$grp" "$CENTRAL_SKIPPED_GROUPS_FILE"; then
                                            published="$published $grp|$ver"
                                        fi
                                    done < .promotion/targets.txt
                                '''
                            }

                            // Each line: group|version
                            def targets = readFile('.promotion/targets.txt').split('\n')
                                .collect { it.trim() }
                                .findAll { it }
                            def skippedGroups = readFile(skippedFile).split('\n')
                                .collect { it.trim() }
                                .findAll { it }
                                .unique()
                            sh "rm -f '${skippedFile}'"
                            env.CENTRAL_SKIPPED_GROUPS = skippedGroups.join(',')
                            env.PUBLISH_TARGETS = targets.collect { it.replace('|', ':') }.join(',')

                            if (skippedGroups) {
                                echo "⚠️  Not published to Maven Central (namespace not registered): ${skippedGroups.join(', ')}"
                            }
                        }
                    }
                }
            }
        }
    }

    // ----------------------------------------------------------------
    // Post actions
    // ----------------------------------------------------------------
    post {
        success {
            script {
                def skippedGroups = env.CENTRAL_SKIPPED_GROUPS?.trim()
                    ? env.CENTRAL_SKIPPED_GROUPS.split(',').toList()
                    : []
                // Each entry: group:version
                def targets = env.PUBLISH_TARGETS?.trim()
                    ? env.PUBLISH_TARGETS.split(',').toList()
                    : []
                def skippedTargets   = targets.findAll { skippedGroups.contains(it.tokenize(':')[0]) }
                def publishedTargets = targets - skippedTargets

                if (!skippedTargets) {
                    if (params.CENTRAL_PUBLISHING_TYPE == 'USER_MANAGED') {
                        echo """
=============================================================
  ✅ Artifacts validated and waiting on Publisher Portal.
  Visit https://central.sonatype.com/publishing/deployments
  to publish or drop the deployment.
=============================================================
"""
                    } else {
                        echo "✅ Artifacts published to Maven Central successfully."
                    }
                } else {
                    def published = publishedTargets.collect { "  • ${it}" }.join('\n')
                    def skipped   = skippedTargets.collect { "  • ${it}" }.join('\n')
                    def summary
                    if (!publishedTargets) {
                        summary = "  ⚠️  Nothing was published to Maven Central."
                    } else if (params.CENTRAL_PUBLISHING_TYPE == 'USER_MANAGED') {
                        summary = """  ✅ Artifacts validated and waiting on Publisher Portal:
${published}

  Visit https://central.sonatype.com/publishing/deployments
  to publish or drop the deployment."""
                    } else {
                        summary = """  ✅ Artifacts published to Maven Central successfully:
${published}"""
                    }
                    echo """
=============================================================
${summary}

  ⚠️  Moved to Nexus releases but NOT published to Maven Central
  (group ID is not under a registered namespace):
${skipped}
=============================================================
"""
                }
            }
        }
        aborted {
            echo "⏹️  Pipeline aborted. If it stopped before 'Move Staging → Releases', nothing was moved."
        }
        failure {
            echo "❌ Pipeline failed. Check the logs above for details."
        }
        cleanup {
            // Remove downloaded artifacts and the selection files to keep workspace clean
            sh "rm -rf '${env.WORKSPACE}/.repository' '${env.WORKSPACE}/.promotion' || true"
        }
    }
}
