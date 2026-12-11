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
//        - by release tag (NEXUS_TAG): exactly the components one release build
//          uploaded (nexus3.sh tags every component it uploads), or
//        - by GROUP_ID + VERSION (+ optional ARTIFACT_ID).
//   2. When selecting by group and version, list the components and wait for
//      confirmation: other projects may share the same group and version.
//   3. Download their artifacts from staging (Maven repo layout).
//   4. Move them from staging → releases (by tag, or one component at a time).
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
build log ("Nexus release tag: ..."). When set, exactly the components carrying this tag are promoted
and GROUP_ID, ARTIFACT_ID, VERSION and GROUP_ID_EXACT are ignored.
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

    found = []
    token = None
    while True:
        params = dict(query)
        if token:
            params['continuationToken'] = token
        url = f'{nexus_base}/service/rest/v1/search?' + urllib.parse.urlencode(params)
        print(f'[DEBUG] GET {url}', file=sys.stderr)
        with urllib.request.urlopen(urllib.request.Request(url, headers=headers)) as resp:
            data = json.load(resp)
        found.extend(data.get('items', []))
        token = data.get('continuationToken')
        if not token:
            break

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
            print('    Another project may share this group and version. Check the list before confirming,')
            print('    or re-run with NEXUS_TAG=<tag> to promote one release build only.')
        elif len(tags) == 1 and not untagged:
            print('')
            print(f'ℹ️  All components carry the tag {tags[0]}. Re-running with NEXUS_TAG={tags[0]}')
            print('    selects exactly this release build without confirmation.')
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
        //    A tag identifies one release build, so it needs no confirmation.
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
        //    With NEXUS_TAG: one move call for the tag, which moves exactly
        //    that release build's components.
        //    Otherwise: one move call per selected component
        //    (group + name + version), so only the components listed above
        //    move, never others that share the group and version.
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
import base64, json, os, sys, traceback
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

    def move(criteria, label):
        params = {'repository': source_repo}
        params.update(criteria)
        url = (f'{nexus_base}/service/rest/v1/staging/move/{urllib.parse.quote(target_repo)}?'
               + urllib.parse.urlencode(params))
        req = urllib.request.Request(url, method='POST', headers=headers)
        try:
            with urllib.request.urlopen(req) as resp:
                status, body = resp.status, resp.read().decode('utf-8', 'replace')
        except urllib.error.HTTPError as e:
            status, body = e.code, e.read().decode('utf-8', 'replace')
        ok = 200 <= status < 300
        print(f"  {'✅' if ok else '❌'} {label}: HTTP {status} {body.strip()[:1000]}")
        return ok, body

    components = []
    with open('.promotion/components.txt') as f:
        for line in f:
            line = line.rstrip('\\n')
            if line:
                components.append(line.split('|'))

    failed = 0
    if tag:
        print(f"📦 Moving all components tagged '{tag}' from '{source_repo}' to '{target_repo}'")
        ok, body = move({'tag': tag}, f'tag {tag}')
        if not ok:
            failed = 1
        else:
            try:
                moved = (json.loads(body).get('data') or {}).get('componentsMoved')
            except ValueError:
                moved = None
            if isinstance(moved, list) and len(moved) != len(components):
                print(f'  ⚠️  Nexus moved {len(moved)} component(s); {len(components)} were found earlier.')
    else:
        print(f"📦 Moving {len(components)} component(s) from '{source_repo}' to '{target_repo}'")
        for g, n, v, _tags in components:
            ok, _ = move({'group': g, 'name': n, 'version': v}, f'{g}:{n}:{v}')
            if not ok:
                failed += 1

    if failed:
        print(f'❌ {failed} staging move operation(s) failed. See ❌ lines above.')
        sys.exit(1)
    print(f"✅ All selected components moved from '{source_repo}' to '{target_repo}'.")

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
        //    above. Each invocation:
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
                            // Each line: group|version
                            def targets = readFile('.promotion/targets.txt').split('\n')
                                .collect { it.trim() }
                                .findAll { it }

                            // maven-central.sh appends each group it skips (namespace not
                            // registered on Maven Central) to this file.
                            def skippedFile = '.central-skipped-groups'
                            sh "rm -f '${skippedFile}'"

                            targets.each { target ->
                                def parts = target.tokenize('|')
                                def grp   = parts[0]
                                def ver   = parts[1]
                                // Use the last segment as a non-empty ARTIFACT_ID label
                                // (maven-central.sh only uses it for the deployment name;
                                // actual artifact IDs are always discovered from the .pom files)
                                def artLabel = grp.tokenize('.').last()
                                echo "🚀 Publishing ${grp}:${ver} to Maven Central..."
                                withEnv([
                                    "M2RELEASE_GROUP_ID=${grp}",
                                    "MVN_RELEASE_VERSION=${ver}",
                                    "ARTIFACT_ID=${artLabel}",
                                    "CENTRAL_SKIPPED_GROUPS_FILE=${env.WORKSPACE}/${skippedFile}"
                                ]) {
                                    sh 'bash "$MAVEN_CENTRAL_SCRIPT"'
                                }
                            }

                            def skippedGroups = fileExists(skippedFile)
                                ? readFile(skippedFile).split('\n').collect { it.trim() }.findAll { it }.unique()
                                : []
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
