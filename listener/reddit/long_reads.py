"""Subreddits where people ask a real question and others take the time to answer it properly.

The Browse page (web and Android) suggests them, with links to their top posts on Reddit. The app
never fetches those lists itself: the links open Reddit, where the extension or the Android app's
browser captures the thread you pick.
"""

from __future__ import annotations

from typing import NamedTuple


class LongRead(NamedTuple):
    name: str  # spelled as Reddit spells it
    topic: str
    about: str  # one line for the Browse page


# Reddit's own `t=` values for a subreddit's top posts, with their labels.
TOP_PERIODS: tuple[tuple[str, str], ...] = (
    ("week", "This week"),
    ("month", "This month"),
    ("year", "This year"),
    ("all", "All time"),
)
DEFAULT_PERIOD = "month"

LONG_READS: tuple[LongRead, ...] = (
    LongRead("AskHistorians", "History and society",
             "Historians answer in depth and cite their sources. Short or unsourced replies are removed."),
    LongRead("AskAnthropology", "History and society",
             "Anthropologists and archaeologists on how people live, and lived."),
    LongRead("AskSocialScience", "History and society",
             "Answers from the social sciences, with the research behind them."),
    LongRead("AskEconomics", "History and society",
             "Economists on prices, jobs, trade and policy, with the reasoning shown."),
    LongRead("askscience", "Science and how things work",
             "Scientists answer questions about the natural world. Experts carry a flair, and guesses are removed."),
    LongRead("AskPhysics", "Science and how things work",
             "Physics questions, from everyday puzzles to black holes."),
    LongRead("AskEngineers", "Science and how things work",
             "Engineers on how things are designed, built and fail, and on the work itself."),
    LongRead("explainlikeimfive", "Science and how things work",
             "Complicated things explained in plain words."),
    LongRead("asklinguistics", "Science and how things work",
             "Linguists on how languages work and change."),
    LongRead("changemyview", "Ideas and debate",
             "Someone posts a view and asks to be persuaded. Every reply has to argue against it."),
    LongRead("askphilosophy", "Ideas and debate",
             "Philosophy questions answered by people who study it."),
    LongRead("TrueAskReddit", "Ideas and debate",
             "Open questions that need more than a one-line answer."),
    LongRead("NoStupidQuestions", "Everyday questions",
             "Any question, however basic. People answer patiently, often at length."),
    LongRead("OutOfTheLoop", "Everyday questions",
             "Why is everyone talking about this? Answers explain the background."),
    LongRead("AskOldPeople", "Everyday questions",
             "People who lived through it on what life was like."),
    LongRead("personalfinance", "Everyday questions",
             "Detailed advice on debt, saving, budgets and retirement."),
    LongRead("AskCulinary", "Everyday questions",
             "Cooks explain the why behind cooking problems."),
    LongRead("IAmA", "Everyday questions",
             "People with unusual jobs or lives answer whatever they're asked."),
)


def period_or_default(period: str | None) -> str:
    return period if period in dict(TOP_PERIODS) else DEFAULT_PERIOD


def top_url(name: str, period: str | None = DEFAULT_PERIOD) -> str:
    """Reddit's list of a subreddit's top posts of the past week, month or year, or of all time."""
    return f"https://www.reddit.com/r/{name}/top/?t={period_or_default(period)}"


def payload() -> list[dict[str, str]]:
    """The picks as the API sends them (the clients build the top-posts links themselves)."""
    return [pick._asdict() for pick in LONG_READS]
