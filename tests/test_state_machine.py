from __future__ import annotations

from rfhackertone.model.state_machine import AlertState, AlertStateMachine


def test_escalates_only_after_persistent_scores() -> None:
    machine = AlertStateMachine()

    for score in [0.99, 0.10, 0.20, 0.30]:
        machine.update(score)
    assert machine.state is AlertState.NORMAL

    for score in [0.96, 0.96, 0.96, 0.96, 0.96]:
        machine.update(score)
    assert machine.state is AlertState.OBSERVE

    for score in [0.99] * 8:
        machine.update(score)
    assert machine.state is AlertState.WATCH

    for score in [1.0] * 12:
        machine.update(score)
    assert machine.state is AlertState.ALERT


def test_hysteresis_requires_low_streak_before_release() -> None:
    machine = AlertStateMachine(release_windows=3)
    for score in [1.0] * 12:
        machine.update(score)
    assert machine.state is AlertState.ALERT

    machine.update(0.2)
    machine.update(0.2)
    assert machine.state is AlertState.ALERT

    transition = machine.update(0.2)
    assert transition.changed
    assert machine.state is AlertState.WATCH
