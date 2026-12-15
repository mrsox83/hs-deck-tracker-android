# Offline coach review

HSC-006, HSC-010 and HSC-016. Python 3.10 or newer. No network or extra dependencies.
Use only completed, trusted Android coach ZIPs and Fusion transport ZIPs. Run the existing strict intake first. The additional checksum check establishes byte consistency only.

1. Run `python coverage_report.py game.zip`. Report partial or failed summaries with the game, impact on advice, available original, recovery and owner. Never treat omission counts as a percentage of decisions.
2. Verify the observer separately for each match. Run `python review.py game.zip --observer 2 --decision 1234` with the correct observer and BEFORE_ACTION source line. Use that single slot projection alongside verified decision-time evidence. Keep future outcomes, archive contents and retrospective rows away from the first assessment.
3. Record the recommended play and assumptions before running `python review.py game.zip --observer 2 --retrospective`. Check the referenced lines. Reassess the counterfactual separately. A later reveal does not establish what the player knew. The final recorded cost does not establish an earlier cost.

The hand line is the most recent observed HAND tag. Slot counts may be incomplete. Engine counters are not player turns. A confirmed choice identifies a selected entity, not every option. Missing controller, ambiguous histories, transforms and resets require caution. Continued games, conflicting results and unsupported inputs require manual review. This helper never changes eligibility or writes to a ledger.

Run `python -m unittest -v` from this directory.
