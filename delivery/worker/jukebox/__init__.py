"""Infinite Jukebox audio analysis pipeline.

Ports the live analysis code from labs/remixatron/Remixatron.py as a
proper installable package (see docs/adr/0003-repo-layout-and-teardown.md),
replacing the sys.path hack application/backend/app.py used to import it.
"""

from jukebox.remixatron import AnalysisInputError, InfiniteJukebox

__all__ = ["AnalysisInputError", "InfiniteJukebox"]
