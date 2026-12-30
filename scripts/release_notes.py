#!/usr/bin/env python3
"""Produce release notes and the machine-readable version marker used by the app."""
import argparse
import json
import re
from pathlib import Path


def stable_changes(version, changelog):
    section = re.search(rf'^## \[{re.escape(version)}\].*?\n(.*?)(?=^## |\Z)', changelog, re.M | re.S)
    if section is None:
        raise ValueError('Add this version to CHANGELOG.md before releasing.')
    return section.group(1).strip()


def nightly_changes(changelog):
    section = re.search(r'^## \[Unreleased\].*?\n(.*?)(?=^## |\Z)', changelog, re.M | re.S)
    return section.group(1).strip() if section else ''


def release_notes(report, tag, changelog, channel='stable'):
    version = report['versionName']
    if channel == 'stable':
        if tag != f'v{version}':
            raise ValueError('Tag must equal v + the APK versionName.')
        body = stable_changes(version, changelog)
    elif channel == 'nightly':
        if tag != f'nightly-{version}':
            raise ValueError('Tag must equal nightly- + the APK versionName.')
        changes = nightly_changes(changelog)
        body = ('RunLocal Nightly build from the nightly branch.\n\n'
                'Experimental channel: the newest features and models with minimal testing. '
                'Installs side by side with the stable RunLocal app.' + (f'\n\n{changes}' if changes else ''))
    else:
        raise ValueError("channel must be 'stable' or 'nightly'.")
    if not report['standalone'] or report['testOnly']:
        raise ValueError('Only a verified standalone distributable APK may be released.')
    return (body + '\n\n'
            f"<!-- runlocal-version-code: {report['versionCode']} -->\n\n"
            f"APK SHA-256: `{report['sha256']}`\n\n"
            f"Signing certificate SHA-256: `{report['certificateSha256']}`\n")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--channel', choices=('stable', 'nightly'), default='stable')
    args = parser.parse_args()
    args.output.write_text(release_notes(json.loads(args.report.read_text()), args.tag,
                                        Path('CHANGELOG.md').read_text(), channel=args.channel))
