# Contributing to R1 Pilot

Thanks for helping make the Rabbit R1 an awesome open-source hardware controller for AI agents!

## Repository Layout

- `bridge/` — Cross-platform Python 3.10+ Agent Bridge daemon, desktop Control Center UI (`pywebview`), encrypted key vault, and pluggable agent adapters.
- `android/` — Native Kotlin Android Home Launcher for the Rabbit R1 (`minSdk 30`, `targetSdk 34`, zero Google Play Services).
- `scripts/` — Flashing guides, MediaTek preloader fastboot helper, ADB provisioner, battery optimizer, desktop app bundler, and Claude Code approval hook.

## Running Tests Locally

### Bridge (Python)
```bash
cd bridge
python3 -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
pytest -v
```

### Android APK (Kotlin)
```bash
cd android
./gradlew assembleDebug
```

## Adding a New Agent Adapter

Create a class inheriting from `AgentAdapter` in `bridge/r1_pilot/adapters/base.py` implementing:
- `is_available() -> bool`
- `list_agents() -> list[AgentSummary]`
- `get_messages(agent_id, limit) -> list[AgentMessage]`
- `send_prompt(agent_id, text, image_path=None) -> str`

Register it in `bridge/r1_pilot/adapters/registry.py` and add unit tests in `bridge/tests/`.
