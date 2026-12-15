"""Offline opponent-hand evidence for completed Android Fusion exports."""
import argparse
import hashlib
import json
import re
import zipfile

LIMIT = 128 * 1024 * 1024


def require(ok, why):
    if not ok:
        raise ValueError(why)


def read_transport(path):
    with zipfile.ZipFile(path) as z:
        def read(name, limit):
            require(z.namelist().count(name) == 1, 'missing or duplicate member')
            require(z.getinfo(name).file_size <= limit, 'oversized input')
            return z.read(name)
        if 'manifest.json' not in z.namelist():
            d = json.loads(read('decision-evidence.json', 16 * 1024 * 1024))
            raw = read('fusion.json', LIMIT)
            require(d['schema'] == 'coach-decision-evidence/1' and
                    d['savedMatchConsistency'] == 'CURRENT' and
                    d['readiness'] in ('PARTIAL', 'READY_WITH_LIMITATIONS','FAILED') and
                    hashlib.sha256(raw).hexdigest() == d['originalSha256'],
                    'unsupported, stale or mismatched coach export')
            game = json.loads(raw)
            game['_reviewCoverage'] = d['readiness']
            return game
        m = json.loads(read('manifest.json', 65536))
        require(m['schema'] == 'hs-fusion-transport/1' and
                m['payloadEntry'] == 'fusion.json', 'unsupported archive')
        raw = read('fusion.json', LIMIT)
        require(len(raw) == m['originalBytes'] and
                hashlib.sha256(raw).hexdigest() == m['originalSha256'], 'payload mismatch')
        game = json.loads(raw)
        identity = m['identity']
        require((game['matchId'], game['revision'], game['fusionVersion']) ==
                (identity['fusedMatchId'], identity['revision'], identity['producer']),
                'identity mismatch')
        return game


def validate(game):
    pairing = game['pairing']
    require(game['schema'] == 'hs-fused-match/1' and pairing['status'] == 'ACCEPTED',
            'need accepted fusion')
    sources = [s for s in game['sources'] if s['type'] == 'ANDROID_POWER_EVIDENCE'
               and s['id'] == pairing['acceptedSourceId']]
    require(len(sources) == 1 and sources[0]['complete'] is True and
            sources[0]['id'] == pairing['acceptedSourceId'] and not game.get('continuations'),
            'need a single completed power source without continuations')
    return sources[0]['id']


def line(ref, source):
    n = ref['sourceLine']
    require(type(n) is int and n > 0 and ref['sourceId'] == source, 'bad evidence')
    return n


def point(item, source):
    return min(line(ref, source) for ref in item['evidence'])


def decision(game, observer, at):
    """Pass A. Project one checkpoint. Never consult final entities or play results."""
    source = validate(game)
    matches = [c for c in game['handHistory']['checkpoints']
               if c['phase'] == 'BEFORE_ACTION' and point(c, source) == at]
    require(len(matches) == 1, 'ambiguous or missing checkpoint')
    c = matches[0]
    require(c['chronologyState'] == 'CURRENT' and c['activeController'] == observer
            and observer in (1, 2), 'verify observer and chronology')
    hands = [h for h in c['hands'] if h['controller'] == 3 - observer]
    require(len(hands) == 1, 'opponent hand unavailable')
    hand = hands[0]
    positions = []
    for card in hand['cards']:
        p = card.get('position')
        refs = card.get('positionEvidence')
        positions.append(p if type(p) is int and 1 <= p <= 10 and refs and
                         all(line(r, source) <= at for r in refs) else None)
    return dict(phase='decision', line=at, rawTurn=c.get('rawTurn'),
                opponentObservedSlots=sorted(p for p in set(positions)
                                             if p and positions.count(p) == 1),
                observedEntries=len(positions),
                uncertain=bool(c.get('warnings') or hand.get('warnings') or
                               None in positions or len(set(positions)) != len(positions)))


def retrospective(game, observer):
    """Pass B. Record observed plays and later reveals only within one epoch."""
    source = validate(game)
    require(observer in (1, 2), 'observer required')
    epochs = {x['chronologyEpoch']: x['entities'] for x in game['entityEpochs']}
    require(len(epochs) == len(game['entityEpochs']), 'duplicate epoch')
    rows = []
    seen = set()
    for event in game['events']:
        if event['kind'] != 'PLAY' or event.get('activeController') not in (None, 3 - observer):
            continue
        at = point(event, source)
        epoch = event['chronologyEpoch']
        eid = event['actorEntityId']
        key = epoch, eid, at
        if key in seen:
            continue
        seen.add(key)
        row = dict(epoch=epoch, playLine=at, entity=eid, rawTurn=event.get('rawTurn'),
                   status='unresolved')
        if event.get('activeController') is not None:
            rows.append(row)
        x = epochs.get(epoch, {}).get(eid)
        if not x or event['chronologyState'] != 'CURRENT':
            continue

        def history(field, value='value'):
            return sorted((line(t['evidence'], source), t[value]) for t in x.get(field, []))

        zones = history('zoneHistory')
        controllers = history('controllerHistory')
        prior = [(n, z) for n, z in zones if n < at]
        if not prior or prior[-1][1] != 'HAND':
            row['status'] = 'hand origin unconfirmed'
            continue
        start = prior[-1][0]
        owners = [v for n, v in controllers if n < at]
        if not owners or owners[-1] != 3 - observer:
            continue
        if event.get('activeController') is None:
            row['attribution'] = 'hand controller only, turn owner unknown'
            rows.append(row)
        row.update(handObservedLine=start, status='identity unconfirmed')
        # Do not assign an identity from a later bounce, transform, or ownership change.
        exits = [(n, z) for n, z in zones if n >= at and z != 'HAND']
        if not exits:
            continue
        exit_line, destination = exits[0]
        if destination not in ('PLAY', 'GRAVEYARD', 'SECRET'):
            continue
        end = next((n for n, z in zones if n > exit_line and z != destination), 10**12)
        if destination == 'SECRET':
            row['secretLine'] = exit_line
        visible = {n for n, v in history('visibilityHistory') if v is True}
        ids = [(n, v) for n, v in history('identityHistory', 'cardId')
               if start <= n < end and v]
        reveals = [(n, v) for n, v in ids if at <= n and n in visible]
        if not reveals or len({v for n, v in ids}) != 1:
            continue
        reveal, card = reveals[0]
        if any(v != 3 - observer for n, v in controllers if start <= n <= reveal):
            continue
        # A reveal after entering play could be a transformation. Only Secrets may wait.
        if reveal > exit_line and destination != 'SECRET':
            continue
        row.update(status='revealed', cardId=card, revealLine=reveal)
        for t in x.get('tagHistory', []):
            if t['name'] not in ('NUM_TURNS_IN_HAND', 'TAG_LAST_KNOWN_COST_IN_HAND'):
                continue
            n = line(t['evidence'], source)
            if reveal <= n < end and str(t['value']).isdigit():
                row.setdefault(t['name'], dict(value=int(t['value']), line=n))
        for choice in game.get('choices', []):
            if choice['type'] != 'GENERAL':
                continue
            confirmed = choice.get('confirmed') or {}
            if confirmed.get('chronologyEpoch') != epoch or not confirmed.get('evidence'):
                continue
            selected = point(confirmed, source)
            if selected > start or any(selected < n < start and z in ('PLAY','HAND','GRAVEYARD')
                                        for n, z in zones):
                continue
            if any(re.search(r' id=' + re.escape(eid) + r' zone=.* player=' +
                             str(3-observer) + r'\]', ref) for ref in confirmed['entityRefs']):
                row['confirmedChoiceLine'] = selected
    return dict(phase='retrospective', coverage=game.get('_reviewCoverage','UNASSESSED'), match=game['matchId'], source=source, plays=rows)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive')
    parser.add_argument('--observer', required=True, type=int, choices=[1, 2])
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--decision', type=int, metavar='LINE')
    group.add_argument('--retrospective', action='store_true')
    args = parser.parse_args()
    data = read_transport(args.archive)
    print(json.dumps(retrospective(data, args.observer) if args.retrospective
                     else decision(data, args.observer, args.decision), indent=2))
