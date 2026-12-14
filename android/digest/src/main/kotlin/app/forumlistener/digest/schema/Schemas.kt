package app.forumlistener.digest.schema

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// The analysis and digest models (listener/schemas.py), with the same JSON.
//
// Classes prefixed X, C, W, S, J and R are the structured outputs requested from the engine (extract,
// consolidate, write, script, judge, revise): every field is required, and optional values are
// nullable, so a reply with a field missing fails to decode, as it fails validation in Python. Their
// JSON schemas come from the Python models (see llm/OutputSchemas.kt). The other classes are what the
// code stores and renders.
//
// The Python Literal types are plain strings here; the allowed values are listed in the comments.
//   ContributionKind: claim fact_claim opinion experience advice question correction agreement joke meta
//   Relation: answers supports opposes qualifies corrects asks jokes none
//   EvidenceType: link data personal_experience claimed_expertise example none
//   Tone: sincere sarcastic humorous hostile          Confidence: high medium low
//   ThreadType: advice recommendation debate judgment expert_qa stories news ama megathread other
//   ExchangeOutcome: conceded unresolved agreed_to_disagree derailed resolved
//   FactStatus: uncontested disputed corrected mixed
//   PointKind: fact_claim opinion experience advice question correction summary verdict answer
//   SectionKind: overview theme facts minority exchanges op_updates participants verdicts whats_new wrap_up
//   Speaker: narrator host_a host_b
//   JudgeLabel: supported partially_supported unsupported misattributed stance_error overstated lost_hedge

// ============================================================== engine outputs
// ------------------------------------------------------------------- extract
@Serializable
data class XEvidence(var type: String, var detail: String?)

@Serializable
data class XContribution(
    var commentId: String,
    var kind: String,
    var summary: String,
    var target: String,
    var relation: String,
    var evidence: XEvidence,
    var quote: String?,
    var tone: String,
    var selfDescribedExpertise: String?,
    var confidence: String,
    var stance: String?,
)

@Serializable
data class XExchange(
    var commentIds: MutableList<String>,
    var participants: MutableList<String>,
    var crux: String,
    var outcome: String,
)

@Serializable
data class ExtractionOutput(
    var contributions: MutableList<XContribution>,
    var exchanges: MutableList<XExchange>,
    var noiseCommentIds: MutableList<String>,
)

// --------------------------------------------------------------- consolidate
@Serializable
data class CVariant(var statement: String, var contributionIds: MutableList<String>)

@Serializable
data class CPosition(
    var key: String,
    var label: String,
    var statement: String,
    var contributionIds: MutableList<String>,
    var variants: MutableList<CVariant>,
    var counters: MutableList<String>,
    var novel: Boolean,
)

@Serializable
data class CTheme(
    var key: String,
    var title: String,
    var question: String?,
    var positions: MutableList<CPosition>,
)

@Serializable
data class CFact(
    var statement: String,
    var contributionIds: MutableList<String>,
    var status: String,
    var disputedBy: MutableList<String>,
)

@Serializable
data class CParticipant(
    var authorKey: String,
    var summary: String,
    var contributionIds: MutableList<String>,
    var changedMind: Boolean,
)

@Serializable
data class ConsolidationOutput(
    var threadType: String,
    var question: String,
    var themes: MutableList<CTheme>,
    var facts: MutableList<CFact>,
    var participants: MutableList<CParticipant>,
    var exchangeIds: MutableList<String>,
    var noiseContributionIds: MutableList<String>,
    var contentNotes: MutableList<String>,
)

// --------------------------------------------------------------------- write
@Serializable
data class WSentence(var text: String, var cites: MutableList<String>, var signpost: Boolean)

@Serializable
data class WSubPoint(
    /** variant, dispute, support, correction or answer. */
    var relation: String,
    var kind: String,
    var sentences: MutableList<WSentence>,
    var quoteFrom: String?,
)

@Serializable
data class WPoint(
    var kind: String,
    var positionId: String?,
    var sentences: MutableList<WSentence>,
    var quoteFrom: String?,
    var subPoints: MutableList<WSubPoint>,
)

@Serializable
data class WSection(
    var outlineId: String,
    var title: String,
    var intro: MutableList<WSentence>,
    var points: MutableList<WPoint>,
)

@Serializable
data class DigestOutput(var tldr: MutableList<WSentence>, var sections: MutableList<WSection>)

@Serializable
data class SSegment(var speaker: String, var sentences: MutableList<WSentence>)

@Serializable
data class SChapter(var title: String, var sectionIds: MutableList<String>, var segments: MutableList<SSegment>)

@Serializable
data class ScriptOutput(var chapters: MutableList<SChapter>)

// --------------------------------------------------------------------- judge
@Serializable
data class JVerdict(var sentenceId: String, var label: String, var reason: String)

@Serializable
data class JudgeOutput(var verdicts: MutableList<JVerdict>)

@Serializable
data class RSentence(
    var sentenceId: String,
    /** rewrite or drop. */
    var action: String,
    var text: String?,
    var cites: MutableList<String>,
)

@Serializable
data class ReviseOutput(var sentences: MutableList<RSentence>)

// ============================================================ stored analysis
@Serializable
data class Contribution(
    var id: String,
    var commentId: String,
    var authorKey: String,
    var kind: String,
    var summary: String,
    var target: String = "post",
    var relation: String = "none",
    var evidenceType: String = "none",
    var evidenceDetail: String? = null,
    var quote: String? = null,
    var tone: String = "sincere",
    var expertise: String? = null,
    var confidence: String = "medium",
    var stance: String? = null,
    var score: Int? = null,
    var depth: Int = 0,
    var isOp: Boolean = false,
    var isUpdate: Boolean = false,
    var createdUtc: Double? = null,
    var chunk: String? = null,
    /** Created by code (e.g. "This." replies counted as agreement). */
    var generated: Boolean = false,
)

@Serializable
data class Exchange(
    var id: String,
    var commentIds: MutableList<String>,
    var participants: MutableList<String>,
    var crux: String,
    var outcome: String,
)

@Serializable
data class PositionStats(
    var authors: Int = 0,
    var comments: Int = 0,
    var contributions: Int = 0,
    var totalScore: Int = 0,
    var maxScore: Int = 0,
    var topLevelAuthors: Int = 0,
    var themeShare: Double = 0.0,
    var threadShare: Double = 0.0,
    /** op_position, agreed, pushed_back, asked or none. */
    var opEngagement: String = "none",
    var earliestUtc: Double? = null,
    var weight: Double = 0.0,
    var phrase: String = "",
    var countPhrase: String = "",
)

@Serializable
data class Variant(var id: String, var statement: String, var contributionIds: MutableList<String>)

@Serializable
data class Position(
    var id: String,
    var themeId: String,
    var label: String,
    var statement: String,
    var contributionIds: MutableList<String>,
    var variants: MutableList<Variant> = mutableListOf(),
    var counters: MutableList<String> = mutableListOf(),
    var novel: Boolean = false,
    var minority: Boolean = false,
    var stats: PositionStats = PositionStats(),
    var rank: Int = 0,
    var selected: Boolean = true,
)

@Serializable
data class Theme(
    var id: String,
    var title: String,
    var question: String? = null,
    var positionIds: MutableList<String>,
    var authors: Int = 0,
    /** single, consensus, lopsided or split. */
    var shape: String = "single",
)

@Serializable
data class Fact(
    var id: String,
    var statement: String,
    var contributionIds: MutableList<String>,
    var status: String = "uncontested",
    var disputedBy: MutableList<String> = mutableListOf(),
    /** Link domains given by the cited comments. */
    var sources: MutableList<String> = mutableListOf(),
    var highStakes: Boolean = false,
)

@Serializable
data class Participant(
    var authorKey: String,
    var summary: String,
    var contributionIds: MutableList<String>,
    var changedMind: Boolean = false,
    /** "op", "most_active", "most_upvoted". */
    var roles: MutableList<String> = mutableListOf(),
)

@Serializable
data class AnalysisCoverage(
    var commentsTotal: Int = 0,
    var commentsSelected: Int = 0,
    var commentsSkippedBudget: Int = 0,
    var commentsNoise: Int = 0,
    var commentsExtracted: Int = 0,
    var commentsFailed: Int = 0,
    var chunks: Int = 0,
    var contributions: Int = 0,
)

@Serializable
data class Analysis(
    var snapshotId: String,
    var engine: String,
    var threadType: String = "other",
    var question: String = "",
    var themes: MutableList<Theme> = mutableListOf(),
    var positions: MutableMap<String, Position> = mutableMapOf(),
    var facts: MutableList<Fact> = mutableListOf(),
    var participants: MutableList<Participant> = mutableListOf(),
    var exchanges: MutableList<Exchange> = mutableListOf(),
    var contributions: MutableMap<String, Contribution> = mutableMapOf(),
    var noiseIds: MutableList<String> = mutableListOf(),
    var unassignedIds: MutableList<String> = mutableListOf(),
    var verdictTally: MutableMap<String, Int>? = null,
    var opUpdateIds: MutableList<String> = mutableListOf(),
    var contentNotes: MutableList<String> = mutableListOf(),
    var coverage: AnalysisCoverage = AnalysisCoverage(),
    var distinctAuthors: Int = 0,
    var warnings: MutableList<String> = mutableListOf(),
)

// ============================================================== digest document
@Serializable
data class Flag(
    var code: String,
    /** error, warning or info. */
    var severity: String,
    var message: String,
    /** check, judge or user. */
    var source: String = "check",
)

@Serializable
data class Sentence(
    var id: String,
    var text: String,
    var cites: MutableList<String> = mutableListOf(),
    var signpost: Boolean = false,
    /** Written by code (intro, coverage), not the writer. */
    var generated: Boolean = false,
    var edited: Boolean = false,
    var flags: MutableList<Flag> = mutableListOf(),
    /** A JudgeLabel, or null. */
    var verdict: String? = null,
)

@Serializable
data class Point(
    var id: String,
    var kind: String,
    /** main, variant, dispute, support, correction or answer. */
    var relation: String = "main",
    var positionId: String? = null,
    var sentences: MutableList<Sentence>,
    var quoteFrom: String? = null,
    var subPoints: MutableList<Point> = mutableListOf(),
)

@Serializable
data class Section(
    var id: String,
    var kind: String,
    var title: String,
    var intro: MutableList<Sentence> = mutableListOf(),
    var points: MutableList<Point> = mutableListOf(),
    var positionIds: MutableList<String> = mutableListOf(),
    var statsLine: String? = null,
    /** high, medium, low or null. */
    var confidence: String? = null,
    var locked: Boolean = false,
    var hidden: Boolean = false,
)

@Serializable
data class ScriptSegment(
    var id: String,
    var speaker: String = "narrator",
    var sentences: MutableList<Sentence>,
)

@Serializable
data class ScriptChapter(
    var id: String,
    var title: String,
    var sectionIds: MutableList<String> = mutableListOf(),
    var segments: MutableList<ScriptSegment>,
    var generated: Boolean = false,
)

@Serializable
data class Script(
    /** narrator or two_hosts. */
    var style: String = "narrator",
    var chapters: MutableList<ScriptChapter>,
    var stale: Boolean = false,
    var wordCount: Int = 0,
    var targetWords: Int = 0,
)

@Serializable
data class SourceRef(
    /** The contribution id. */
    var id: String,
    var commentId: String,
    var authorKey: String,
    var kind: String,
    var summary: String,
    var quote: String? = null,
    var excerpt: String = "",
    var score: Int? = null,
    var url: String,
    var createdUtc: Double? = null,
    var isOp: Boolean = false,
    var depth: Int = 0,
    var expertise: String? = null,
    var evidence: String? = null,
)

@Serializable
data class AuthorRef(
    var key: String,
    var username: String,
    var isOp: Boolean = false,
    var speakable: String? = null,
    /** e.g. "a commenter who says they're a nurse". */
    var descriptor: String? = null,
    /** Named in audio under the "main participants" setting. */
    var main: Boolean = false,
    var url: String? = null,
)

@Serializable
data class PositionRef(
    var id: String,
    var label: String,
    var statement: String,
    var phrase: String,
    var countPhrase: String,
    var authors: Int,
    var minority: Boolean = false,
    var themeId: String = "",
)

@Serializable
data class Verification(
    var checkedAt: String,
    var judge: String = "skipped",
    var sentencesChecked: Int = 0,
    var errors: Int = 0,
    var warnings: Int = 0,
    var unsupported: Int = 0,
    var revised: Int = 0,
    var dropped: Int = 0,
    var wholeDigest: MutableList<Flag> = mutableListOf(),
    var holdAudio: Boolean = false,
    var summary: String = "",
)

@Serializable
data class ThreadMeta(
    var postId: String,
    var title: String,
    var subreddit: String,
    var url: String,
    var author: String,
    var createdUtc: Double? = null,
    var capturedAt: String,
    var numComments: Int? = null,
    var flair: String? = null,
    var isSelf: Boolean = true,
    var linkDomain: String? = null,
    var nsfw: Boolean = false,
    var locked: Boolean = false,
    var archived: Boolean = false,
)

@Serializable
data class CostInfo(
    var usd: Double = 0.0,
    var inputTokens: Int = 0,
    var outputTokens: Int = 0,
    var calls: Int = 0,
    var cachedCalls: Int = 0,
    var byStage: MutableMap<String, Double> = mutableMapOf(),
)

const val DIGEST_FORMAT = "forum-listener.digest.v1"

@Serializable
data class DigestDoc(
    var format: String = DIGEST_FORMAT,
    var snapshotId: String,
    var thread: ThreadMeta,
    /** DigestOptions as JSON. */
    var options: JsonObject,
    var engine: String,
    var threadType: String,
    var question: String,
    var tldr: MutableList<Sentence> = mutableListOf(),
    var sections: MutableList<Section> = mutableListOf(),
    var script: Script? = null,
    var coverageNote: String = "",
    var coverage: JsonObject = JsonObject(emptyMap()),
    var sources: MutableMap<String, SourceRef> = mutableMapOf(),
    var authors: MutableMap<String, AuthorRef> = mutableMapOf(),
    var positions: MutableMap<String, PositionRef> = mutableMapOf(),
    var verdictTally: MutableMap<String, Int>? = null,
    var contentNotes: MutableList<String> = mutableListOf(),
    var verification: Verification? = null,
    var cost: CostInfo = CostInfo(),
    var createdAt: String,
    var previousSnapshotId: String? = null,
    /** Artifact-cache key of the Analysis behind this digest (for regeneration). */
    var analysisKey: String = "",
    /** Contributions posted since the previous capture. */
    var newContributionIds: MutableList<String> = mutableListOf(),
) {
    /** (location, sentence) for every sentence: "tldr", a section id, or "script:<chapter id>". */
    fun allSentences(includeScript: Boolean = true): Sequence<Pair<String, Sentence>> = sequence {
        for (s in tldr) yield("tldr" to s)
        for (section in sections) {
            for (s in section.intro) yield(section.id to s)
            val stack = ArrayList<Point>(section.points)
            while (stack.isNotEmpty()) {
                val point = stack.removeAt(0)
                for (s in point.sentences) yield(section.id to s)
                stack.addAll(0, point.subPoints)
            }
        }
        val script = script
        if (includeScript && script != null) {
            for (chapter in script.chapters) {
                for (segment in chapter.segments) {
                    for (s in segment.sentences) yield("script:${chapter.id}" to s)
                }
            }
        }
    }
}
