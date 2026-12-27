"""Preview selected merged work PRs; only --publish creates a new upstream PR."""

from pathlib import Path
import subprocess
import sys
import tempfile

REVISION = '4b1a7b774dd30bb1f3203733e887090ff9a41a4a'

if sys.argv[1:3] != ['work', 'main']:
    sys.exit('usage: python3 scripts/open_upstream_pr.py work main --pr NUMBER --issue NUMBER --title TITLE [--publish]')
with tempfile.TemporaryDirectory() as root:
    for file in ('submission_policy.py', 'submit_upstream.py'):
        path = f'repos/leejongyoung/egovframe-docs/contents/scripts/{file}?ref={REVISION}'
        data = subprocess.check_output(['gh', 'api', '--hostname', 'github.com', '-H',
                                        'Accept: application/vnd.github.raw+json', path])
        (Path(root) / file).write_bytes(data)
    sys.exit(subprocess.call([sys.executable, '-E', '-s', str(Path(root) / 'submit_upstream.py'),
                              'leejongyoung/egovframe-msa-common-components', 'eGovFramework/egovframe-msa-common-components', *sys.argv[1:]]))
