package app.forumlistener.local

import app.forumlistener.data.api.SubredditPick

/**
 * Deep answers: subreddits where people ask a real question and others take the time to answer
 * it properly. The same list as the server's (listener/reddit/deep_answers.py); the Browse page
 * links to their top posts on Reddit.
 */
internal object DeepAnswers {
    val PICKS: List<SubredditPick> = listOf(
        SubredditPick("AskHistorians", "History and society",
            "Historians answer in depth and cite their sources. Short or unsourced replies are removed."),
        SubredditPick("AskAnthropology", "History and society",
            "Anthropologists and archaeologists on how people live, and lived."),
        SubredditPick("AskSocialScience", "History and society",
            "Answers from the social sciences, with the research behind them."),
        SubredditPick("AskEconomics", "History and society",
            "Economists on prices, jobs, trade and policy, with the reasoning shown."),
        SubredditPick("askscience", "Science and how things work",
            "Scientists answer questions about the natural world. Experts carry a flair, and guesses are removed."),
        SubredditPick("AskPhysics", "Science and how things work",
            "Physics questions, from everyday puzzles to black holes."),
        SubredditPick("AskEngineers", "Science and how things work",
            "Engineers on how things are designed, built and fail, and on the work itself."),
        SubredditPick("explainlikeimfive", "Science and how things work",
            "Complicated things explained in plain words."),
        SubredditPick("asklinguistics", "Science and how things work",
            "Linguists on how languages work and change."),
        SubredditPick("changemyview", "Ideas and debate",
            "Someone posts a view and asks to be persuaded. Every reply has to argue against it."),
        SubredditPick("askphilosophy", "Ideas and debate",
            "Philosophy questions answered by people who study it."),
        SubredditPick("TrueAskReddit", "Ideas and debate",
            "Open questions that need more than a one-line answer."),
        SubredditPick("NoStupidQuestions", "Everyday questions",
            "Any question, however basic. People answer patiently, often at length."),
        SubredditPick("OutOfTheLoop", "Everyday questions",
            "Why is everyone talking about this? Answers explain the background."),
        SubredditPick("AskOldPeople", "Everyday questions",
            "People who lived through it on what life was like."),
        SubredditPick("personalfinance", "Everyday questions",
            "Detailed advice on debt, saving, budgets and retirement."),
        SubredditPick("AskCulinary", "Everyday questions",
            "Cooks explain the why behind cooking problems."),
        SubredditPick("IAmA", "Everyday questions",
            "People with unusual jobs or lives answer whatever they're asked."),
    )

    /** The same picks by name only (the API's `suggestions`). */
    val SUGGESTIONS: List<String> = PICKS.map { it.name }
}
