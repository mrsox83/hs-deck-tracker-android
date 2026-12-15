import unittest
from review import decision, retrospective, read_transport
import json
import zipfile
import io


def ref(n):
    return dict(sourceId='power', sourceLine=n)


def value(n,v):
    return dict(value=v,evidence=ref(n))


class Evidence(unittest.TestCase):
    def setUp(self):
        self.x = dict(zoneHistory=[value(2,'HAND'),value(12,'PLAY')],
                      visibilityHistory=[value(11,True)],
                      identityHistory=[dict(cardId='TEST',evidence=ref(11))],
                      controllerHistory=[value(1,1)])
        self.event = dict(kind='PLAY',activeController=1,actorEntityId='7',
                          evidence=[ref(10)],chronologyState='CURRENT',chronologyEpoch=0)
        self.slot = dict(entityId='7',cardId='INVISIBLE',cost=7,position=3,positionEvidence=[ref(5)])
        check = dict(phase='BEFORE_ACTION',activeController=2,chronologyState='CURRENT',
                     hands=[dict(controller=1,cards=[self.slot])],evidence=[ref(6)])
        self.game = dict(schema='hs-fused-match/1',matchId='game',
                         sources=[dict(id='power',complete=True,type='ANDROID_POWER_EVIDENCE')],
                         pairing=dict(status='ACCEPTED',acceptedSourceId='power'),
                         entityEpochs=[dict(chronologyEpoch=0,entities={'7':self.x})],
                         handHistory=dict(checkpoints=[check]),events=[self.event])

    def row(self):
        return retrospective(self.game,2)['plays'][0]

    def test_no_future_or_private_identity(self):
        before = decision(self.game,2,6)
        self.x.clear()
        self.slot.update(cardId='ANOTHER',cost=1)
        self.game['events'].clear()
        self.assertEqual(before,decision(self.game,2,6))
        self.assertEqual(before['opponentObservedSlots'],[3])
        self.assertNotIn('INVISIBLE',str(before))
        self.assertNotIn('cost',str(before))

    def test_late_position(self):
        self.slot['positionEvidence']=[ref(9)]
        self.assertEqual(decision(self.game,2,6)['opponentObservedSlots'],[])

    def test_wrong_observer(self):
        with self.assertRaises(ValueError): decision(self.game,1,6)

    def test_play_reveal(self):
        self.assertEqual(self.row()['cardId'],'TEST')

    def test_rewind(self):
        self.event['chronologyEpoch']=1
        self.game['entityEpochs'].append(dict(chronologyEpoch=1,entities={}))
        self.assertNotIn('cardId',self.row())

    def test_ambiguous_epoch(self):
        self.game['entityEpochs']*=2
        with self.assertRaises(ValueError): self.row()

    def test_changed_owner(self):
        self.x['controllerHistory'].append(value(8,2))
        self.assertNotIn('cardId',self.row())

    def test_transform(self):
        self.x['identityHistory'].append(dict(cardId='OTHER',evidence=ref(13)))
        self.assertNotIn('cardId',self.row())

    def test_secret(self):
        self.x['zoneHistory'][1]=value(10,'SECRET')
        self.assertEqual(self.row()['revealLine'],11)

    def test_bounce(self):
        self.x['zoneHistory']=[value(2,'HAND'),value(10,'SECRET'),value(11,'HAND')]
        self.assertNotIn('cardId',self.row())

    def test_early_private_identity(self):
        self.x['identityHistory'][0]['evidence']=ref(3)
        self.assertNotIn('cardId',self.row())

    def test_only_confirmed_same_epoch(self):
        c=dict(type='GENERAL',confirmed=dict(entityRefs=['[entityName=X id=7 zone=SETASIDE player=1]'],
                                             evidence=[ref(1)],chronologyEpoch=0))
        self.game['choices']=[c]
        self.assertEqual(self.row()['confirmedChoiceLine'],1)
        c['confirmed']['chronologyEpoch']=1
        self.assertNotIn('confirmedChoiceLine',self.row())

    def test_repeated_event(self):
        self.game['events']*=2
        self.assertEqual(len(retrospective(self.game,2)['plays']),1)

    def test_incomplete(self):
        self.game['sources'][0]['complete']=False
        with self.assertRaises(ValueError): self.row()

    def test_pairing(self):
        self.game['pairing']['status']='REVIEW'
        with self.assertRaises(ValueError): self.row()

    def test_wrong_source(self):
        self.event['evidence'][0]['sourceId']='other'
        with self.assertRaises(ValueError): self.row()

    def test_modified_archive(self):
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w') as z:
            z.writestr('fusion.json',b'{}')
            z.writestr('manifest.json',json.dumps(dict(schema='hs-fusion-transport/1',
                      payloadEntry='fusion.json',originalBytes=2,originalSha256='wrong')))
        with self.assertRaisesRegex(ValueError,'payload mismatch'):read_transport(buf)

    def test_controller_only(self):
        self.event.pop('activeController')
        self.assertIn('unknown',self.row()['attribution'])
        self.x['controllerHistory']=[]
        self.assertFalse(retrospective(self.game,2)['plays'])

    def test_second_game(self):
        self.game['sources'].insert(0,dict(id='another',type='ANDROID_POWER_EVIDENCE',complete=True))
        self.assertEqual(self.row()['cardId'],'TEST')

    def test_duplicate_source(self):
        self.game['sources']*=2
        with self.assertRaises(ValueError): self.row()

class Coverage(unittest.TestCase):
    def test_deadline(self):
        from coverage_report import summarize
        msg=summarize(dict(readiness='PARTIAL', omissions=['COMPANION_DEADLINE_REACHED',
                      'ENCLOSING_WINDOW_LIMIT: 291 not projected']))
        self.assertIn('291',msg)
        self.assertIn('unknown',msg)
        self.assertIn('Original Fusion',msg)

    def test_bad_zip(self):
        from coverage_report import report
        self.assertIn('REVIEW REQUIRED',report(io.BytesIO(b'broken')))

    def test_ready(self):
        from coverage_report import summarize
        self.assertNotIn('PARTIAL',summarize(dict(readiness='READY_WITH_LIMITATIONS',omissions=[])))

    def test_failed_summary(self):
        from coverage_report import summarize
        self.assertIn('FAILED SUMMARY',summarize(dict(readiness='FAILED',omissions=[])))
