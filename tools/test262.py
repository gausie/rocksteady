"""Compare Test262 evidence by (file, variant) without relying on local Git notes."""
import argparse
from collections import Counter
import gzip
import hashlib
import json
from pathlib import Path
import subprocess

PASS = 'harness-pass'
BASELINE = Path('src/test/test262-baseline')
ORIGINS = {
    'parse': {'EARLY'},
    'resolution': {'LINKAGE'},
    'runtime': {'GUEST_ERROR', 'UNINITIALIZED', 'GLOBAL_DECLARATION',
                'UNBOUND_READ', 'UNBOUND_WRITE', 'EARLY'},
}


def read(report):
    rows = {}
    opener = gzip.open if report.suffix == '.gz' else open
    with opener(report, 'rt', encoding='utf-8') as stream:
        for line in stream:
            path, mode, result = line.rstrip('\n').split('\t', 2)
            key = path, mode
            if not result or key in rows or result.startswith('runner-'):
                raise ValueError(f'Invalid row in {report}: {line}')
            rows[key] = result
    return rows


def strict_results(raw, decisions):
    strict = {key: status for key, status in raw.items() if key[1] in ('strict', 'module')}
    for key, decision in decisions.items():
        original, result, reason = decision.split('\t', 2)
        if strict.get(key) != original or not reason or result.startswith('runner-'):
            raise ValueError(f'Invalid compatibility evidence for {key}')
        if result == 'excluded':
            del strict[key]
        else:
            strict[key] = result
    return strict


def negative_tests(raw, negatives):
    tests = set()
    for key, evidence in negatives.items():
        phase, error, origin, message = evidence.split('\t')
        if (raw.get(key) != PASS or origin not in ORIGINS.get(phase, ())
                or not error or not message.startswith(error + ':')):
            raise ValueError(f'Invalid negative evidence for {key}')
        tests.add((*key, phase, error))
    return tests


def fingerprint(keys):
    digest = hashlib.sha256()
    for key in sorted(keys):
        digest.update(('\t'.join(key) + '\n').encode())
    return dict(count=len(keys), sha256=digest.hexdigest())


def failures(rows):
    return {key for key, value in rows.items() if value != PASS}


def expectations(revision, raw, strict, negatives):
    excluded = {k for k in raw if k[1] in ('strict', 'module') and k not in strict}
    return dict(test262=revision, inventory=fingerprint(raw), excluded=fingerprint(excluded),
                negatives=fingerprint(negatives))


def compare(revision, raw, decisions, evidence, expected, unresolved):
    strict = strict_results(raw, decisions)
    negatives = negative_tests(raw, evidence)
    # A newly passing negative may add evidence. Previously verified negatives must all remain.
    retained = {row for row in negatives if row[:2] not in unresolved}
    actual = expectations(revision, raw, strict, retained)
    differences = [name for name in actual if actual[name] != expected[name]]
    if not unresolved <= raw.keys():
        differences.append('missing known variants')
    failed = failures(raw)
    lost = failed - unresolved
    # A prior failure does not excuse an exhausted budget, an incomplete
    # async test, a broken harness or an unverified negative.
    incomplete = {k for k in failed & unresolved
                  if raw[k] not in ('fail', 'compile-error', 'runtime-error', 'resolution-error')}
    incompatible = failures(strict)
    gains = unresolved - failed
    return dict(test262=revision, counts=Counter(raw.values()), variants=len(raw),
                strict_profile=len(strict), verified_negative=len(negatives),
                changed=differences, gained=sorted(gains), lost=sorted(lost),
                incompatible=sorted(incompatible), incomplete=sorted(incomplete))


def require_pass(report):
    errors = [f'Baseline mismatch in {field}' for field in report['changed']]
    for group in ('lost', 'incompatible', 'incomplete'):
        keys = report[group]
        if keys:
            errors.append(f'{len(keys)} {group} variant' + ('s' if len(keys) != 1 else ''))
            errors.extend(f'  {path} {mode}' for path, mode in keys[:10])
    if errors:
        raise ValueError('Test262 regression or evidence mismatch\n' + '\n'.join(errors))


def checkout(path):
    def git(*args):
        return subprocess.check_output(['git', '-C', path, *args], text=True).strip()
    if git('status', '--porcelain', '--untracked-files=all'):
        raise ValueError(f'Expected a clean Test262 checkout in {path}')
    return git('rev-parse', 'HEAD')


def baseline(folder=BASELINE):
    expected = json.loads((folder / 'baseline.json').read_text())
    with (folder / 'unresolved.tsv').open(encoding='utf-8') as rows:
        entries = [tuple(row.rstrip('\n').split('\t')) for row in rows]
    if entries != sorted(set(entries)) or any(len(row) != 2 for row in entries):
        raise ValueError('Expected sorted, unique file and mode pairs in unresolved.tsv')
    return expected, set(entries)


def write_baseline(folder, revision, raw, decisions, evidence):
    strict = strict_results(raw, decisions)
    negatives = negative_tests(raw, evidence)
    expected = expectations(revision, raw, strict, negatives)
    folder.mkdir(exist_ok=True)
    (folder / 'baseline.json').write_text(json.dumps(expected, indent=2) + '\n')
    with (folder / 'unresolved.tsv').open('w', encoding='utf-8') as stream:
        for path, mode in sorted(failures(raw)):
            stream.write(f'{path}\t{mode}\n')


def pinned():
    directory = Path('build')
    revision = checkout('test262')
    if revision != Path('test262.rev').read_text().strip():
        raise ValueError('Test262 checkout does not match test262.rev')
    raw = read(directory / 'suite.tsv')
    decisions = read(directory / 'suite.tsv.profile.tsv')
    evidence = read(directory / 'suite.tsv.negative.tsv')
    write_baseline(directory / 'test262-baseline', revision, raw, decisions, evidence)
    report = compare(revision, raw, decisions, evidence, *baseline())
    (directory / 'test262.json').write_text(json.dumps(report, indent=2) + '\n')
    print(f"Test262 {revision[:10]}  {report['counts'][PASS]:,} / {len(raw):,} upstream, "
          f"{len(report['gained'])} gained, {len(report['lost'])} lost, "
          f"{len(evidence):,} verified negatives")
    require_pass(report)
    return raw


def sources(directory, outcomes):
    files = subprocess.check_output(
        ['git', '-C', directory, 'ls-files', '--stage', '-z', 'test'], text=True)
    sources = {}
    for entry in files.rstrip('\0').split('\0'):
        metadata, path = entry.split('\t', 1)
        if path.endswith('.js') and not path.endswith('_FIXTURE.js'):
            sources[path.removeprefix('test/')] = metadata.split()[1]
    if not sources or sources.keys() != {key[0] for key in outcomes}:
        raise ValueError(f'Incomplete inventory for {directory}')
    return sources


def changes(before, after, old_sources, new_sources):
    for key in sorted(before.keys() | after.keys()):
        path, mode = key
        if key not in before:
            change = 'added'
        elif key not in after:
            change = 'removed'
        elif old_sources[path] != new_sources[path]:
            change = 'modified'
        elif before[key] != after[key]:
            change = 'result'
        else:
            continue
        yield change, path, mode, before.get(key, '-'), after.get(key, '-')


def candidate(directory, before):
    revision = checkout(directory)
    after = read(Path('build/candidate.tsv'))
    negatives = negative_tests(after, read(Path('build/candidate.tsv.negative.tsv')))
    delta = list(changes(before, after, sources('test262', before), sources(directory, after)))
    with Path('build/candidate-changes.tsv').open('w', encoding='utf-8') as stream:
        for row in delta:
            stream.write('\t'.join(row) + '\n')
    report = dict(test262=revision, compared_to=checkout('test262'), variants=len(after),
                  counts=Counter(after.values()), verified_negative=len(negatives),
                  changes=Counter(row[0] for row in delta))
    Path('build/candidate.json').write_text(json.dumps(report, indent=2) + '\n')
    print(f"Separate inventory {revision[:10]}  {report['counts'][PASS]:,} / {len(after):,} upstream")
    print(dict(report['changes']))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--compare', type=Path)
    args = parser.parse_args()
    try:
        if args.compare:
            candidate(args.compare, read(Path('build/suite.tsv')))
        else:
            pinned()
    except ValueError as error:
        raise SystemExit(str(error))
