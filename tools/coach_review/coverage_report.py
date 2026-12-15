"""Report export quality separately from competitive eligibility."""
import json
from pathlib import Path
import re
import sys
import zipfile

from review import read_transport, validate


def summarize(d):
    notes = d.get('omissions', [])
    reasons = []
    if any('COMPANION_DEADLINE_REACHED' in s for s in notes):
        reasons.append('The automatic summary ran out of time. Total missed decisions unknown.')
    for s in notes:
        m = re.search(r'ENCLOSING_WINDOW_LIMIT:\s*(\d+) not projected', s)
        if m:
            reasons.append(f"The window limit skipped {m[1]} projections.")
    if not reasons and notes:
        reasons.append('The export lists additional omissions.')
    if d.get('readiness') != 'READY_WITH_LIMITATIONS' or reasons:
        return (('FAILED SUMMARY · ' if d.get('readiness') == 'FAILED' else 'PARTIAL · ') + ' '.join(reasons or ['Automatic summary incomplete.']) +
                ' Original Fusion payload passed its checksum. Coach should review the original '
                'before grading affected plays and flag unresolved decisions. No re-export needed yet.')
    return 'Summary available. Original checksum passed. Raw capture and decision coverage still need review.'


def report(path):
    try:
        game = read_transport(path)
        validate(game)
        with zipfile.ZipFile(path) as z:
            if 'manifest.json' in z.namelist():
                return 'Original transport verified. No automatic summary assessed. Coach should use original evidence.'
            return summarize(json.loads(z.read('decision-evidence.json')))
    except (OSError, RuntimeError, ValueError, TypeError, KeyError, AttributeError, zipfile.BadZipFile):
        return ('REVIEW REQUIRED · Could not verify this package for automatic review. '
                'Keep the original. Coach should check pairing, completion, format and integrity '
                'before grading. Request a fresh export only if recovery fails.')


if __name__ == '__main__':
    for name in sys.argv[1:]:
        print(Path(name).name, report(name))
