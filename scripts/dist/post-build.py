#!/usr/bin/env python3
"""Reply to an accepted build request with its verified Actions artifact link.

Run only in the trusted controller's separate notification job; no PR checkout,
artifact execution, signing material, or contents-write permission is needed.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

import request

import official_repo

REPOSITORY = official_repo.LEGACY_NAME
CONNECTED_ISSUES_QUERY = (
    'query($owner: String!, $name: String!, $pr: Int!, $after: String) {'
    ' repository(owner: $owner, name: $name) {'
    ' pullRequest(number: $pr) {'
    ' closingIssuesReferences(first: 100, after: $after) {'
    ' pageInfo { hasNextPage endCursor }'
    ' nodes { number state repository { databaseId } }'
    ' } } } }'
)


def api(path, method=None, payload=None, paginate=False):
    args = ['gh', 'api', f'repos/{official_repo.name()}/{path}']
    if paginate:
        args += ['--paginate', '--slurp']
    if method:
        args += ['--method', method, '--input', '-']
    return json.loads(subprocess.check_output(args, input=json.dumps(payload) if method else None, text=True))


def graphql(query, variables):
    args = ['gh', 'api', 'graphql', '-f', f'query={query}']
    for key, value in variables.items():
        if value is None:
            continue
        args += ['-F' if type(value) is int else '-f', f'{key}={value}']
    data = json.loads(subprocess.check_output(args, text=True))
    if data.get('errors'):
        raise ValueError('GraphQL query returned errors')
    return data


def connected_issues(pr):
    """Return open same-repository issues linked to close with this PR."""
    if type(pr) is not int or pr <= 0:
        return []
    owner, name = official_repo.name().split('/', 1)
    issues = []
    after = None
    for _ in range(10):
        data = graphql(CONNECTED_ISSUES_QUERY, {'owner': owner, 'name': name, 'pr': pr, 'after': after})
        closing = (((data.get('data') or {}).get('repository') or {}).get('pullRequest') or {}).get('closingIssuesReferences') or {}
        for node in closing.get('nodes') or []:
            if not isinstance(node, dict):
                continue
            number = node.get('number')
            repo_id = (node.get('repository') or {}).get('databaseId')
            if (type(number) is int and number > 0 and number != pr
                    and node.get('state') == 'OPEN'
                    and repo_id == official_repo.REPOSITORY_ID):
                issues.append(str(number))
        page_info = closing.get('pageInfo') or {}
        if not page_info.get('hasNextPage') or not page_info.get('endCursor'):
            break
        after = page_info['endCursor']
    return sorted(set(issues), key=int)


def connected_issue_body(body, pr):
    lines = body.split('\n', 2)
    if len(lines) < 3 or not lines[1].startswith('Your `/build-dist '):
        raise ValueError('Unexpected build reply format')
    heading = lines[1].replace('Your ', 'A ', 1).replace(' test build is ready.', f' test build for PR #{pr} is ready.', 1)
    return f'{lines[0]}\n{heading}\n{lines[2]}'


def reply(event):
    official_repo.require_context()
    if os.environ.get('GITHUB_REF') != 'refs/heads/main':
        raise ValueError('Build replies require the official main controller')
    if os.environ.get('GITHUB_EVENT_NAME') != 'issue_comment':
        raise ValueError('Build replies require an issue/PR comment request')
    target = request.requested_target('issue_comment', event)
    if target is None or target != os.environ['TARGET']:
        raise ValueError('Not an accepted build request')
    issue, comment, run = str(event['issue']['number']), str(event['comment']['id']), os.environ['GITHUB_RUN_ID']
    if not all(re.fullmatch(r'[1-9][0-9]*', n) for n in [issue, comment, run]):
        raise ValueError('Invalid request/run identity')
    pr = request.requested_pr('issue_comment', event)
    sha = os.environ['SOURCE_SHA'] if pr else os.environ['GITHUB_SHA']
    head_repo = os.environ['HEAD_REPO'] if pr else official_repo.name()
    if not re.fullmatch(r'[0-9a-f]{40}', sha) or not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', head_repo):
        raise ValueError('Invalid build source identity')
    source = f'pr{pr}' if pr else 'main'
    name = f'distribution-{source}-{target}-{sha}'
    pages = api(f'actions/runs/{run}/artifacts?per_page=100', paginate=True)
    artifacts = [a for page in pages for a in page['artifacts'] if a['name'] == name and not a['expired']]
    if len(artifacts) != 1:
        raise ValueError('Expected exactly one unexpired verified build artifact')
    artifact = artifacts[0]
    if type(artifact['id']) is not int or artifact['id'] <= 0:
        raise ValueError('Invalid artifact identity')
    url = f'https://github.com/{official_repo.name()}/actions/runs/{run}'
    marker = f'<!-- build-dist-reply:{comment}:{run} -->'
    body = (f'{marker}\n'
            f'Your `/build-dist {target}` test build is ready.\n\n'
            f'**[Download the APK ZIP]({url}/artifacts/{artifact["id"]})** '
            f'(GitHub sign-in required; expires {artifact["expires_at"]}). '
            f'[Build logs]({url}).\n\n'
            f'Source: {"PR #" + str(pr) if pr else "main"} at '
            f'[`{sha[:12]}`](https://github.com/{head_repo}/commit/{sha}). '
            'The ZIP contains the requested production-signed APKs and `build-info.json`.\n\n'
            '**Test build:** updates the matching existing app and retains its data. '
            'Back up settings/data first; Android may reject a lower versionCode. '
            'Sensor/device behavior still needs testing. This is not an updater release.')
    return issue, marker, body


def post(issue, marker, body):
    pages = api(f'issues/{issue}/comments?per_page=100', paginate=True)
    # Reruns update our own reply; a user cannot plant a marker to redirect edits.
    existing = [c for page in pages for c in page
                if c['user']['login'] == 'github-actions[bot]' and c['body'].startswith(marker + '\n')]
    if existing:
        api(f'issues/comments/{existing[-1]["id"]}', 'PATCH', {'body': body})
    else:
        api(f'issues/{issue}/comments', 'POST', {'body': body})


def lookup_connected_issues(pr):
    if pr is None:
        return []
    try:
        return connected_issues(pr)
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        print(f'::warning::Skipped posting build reply to connected issues for PR #{pr}: {error}', file=sys.stderr)
        return []


def post_connected_issues(pr, marker, body):
    targets = lookup_connected_issues(pr)
    if not targets:
        return []
    posted = []
    linked_body = connected_issue_body(body, pr)
    for target_issue in targets:
        try:
            post(target_issue, marker, linked_body)
            posted.append(target_issue)
        except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
            print(f'::warning::Failed to post build reply to connected issue #{target_issue}: {error}', file=sys.stderr)
    return posted


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--dry-run', action='store_true', help='Validate the real request/artifact and print the reply without posting')
    args = parser.parse_args()
    event = json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text())
    issue, marker, body = reply(event)
    pr = request.requested_pr(os.environ['GITHUB_EVENT_NAME'], event)
    if args.dry_run:
        print(body)
        targets = lookup_connected_issues(pr)
        if targets:
            print(f'\nConnected issues: {", ".join("#" + i for i in targets)}')
    else:
        post(issue, marker, body)
        post_connected_issues(pr, marker, body)


if __name__ == '__main__':
    main()
