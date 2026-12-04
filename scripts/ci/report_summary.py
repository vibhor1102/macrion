# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

import os
from pathlib import Path
import sys


def escape_markdown(text: str) -> str:
    return text.replace("|", "\\|").replace("\n", " ").strip()


def truncate(text: str, max_length: int = 150) -> str:
    text = text.strip()
    return text if len(text) <= max_length else text[:max_length] + "…"


def incomplete_report_notes(unreadable_reports: int) -> list[str]:
    notes = []
    outcome = os.environ.get("MACRION_VERIFICATION_OUTCOME")
    if outcome and outcome != "success":
        notes.append("The Gradle check did not complete successfully. See its step log for details.")
    if unreadable_reports:
        notes.append(f"{unreadable_reports} XML report(s) could not be read. See the summary step log for details.")
    return notes


def output_summary(content: str):
    print(content)
    summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_file:
        try:
            with Path(summary_file).open("a", encoding="utf-8") as output:
                output.write(content + "\n")
        except OSError as error:
            print(f"Error writing to GITHUB_STEP_SUMMARY: {error}", file=sys.stderr)
