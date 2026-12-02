package org.edena.store.elastic

case class ElasticSetting(
  // refresh policies
  saveRefresh: RefreshPolicy.Value = RefreshPolicy.None,
  saveBulkRefresh: RefreshPolicy.Value = RefreshPolicy.None,
  updateRefresh: RefreshPolicy.Value = RefreshPolicy.None,
  updateBulkRefresh: RefreshPolicy.Value = RefreshPolicy.None,
  // a delete by id (also each id of `delete(ids)`, a request per id): WaitFor or Immediate make a `find` right after
  // it miss the document (WaitFor waits for the next refresh, Immediate forces one per request)
  deleteRefresh: RefreshPolicy.Value = RefreshPolicy.None,

  // scrolling/streaming
  scrollBatchSize: Int = 1000,
  @Deprecated // not supported anymore
  useDocScrollSort: Boolean = true,

  // index def
  indexFieldsLimit: Int = 10000,
  indexSingleTypeMapping: Boolean = true, // will be enforced in 6.x // TODO: remove

  // highlighting - https://www.elastic.co/guide/en/elasticsearch/reference/7.17/highlighting.html
  highlighterType: Option[String] = None,   // unified, plain, and fvh
  highlightFragmentOffset: Option[Int] = None,
  highlightFragmentSize: Option[Int] = None,
  highlightNumberOfFragments: Option[Int] = None,
  highlightPreTag: Option[String] = None,
  highlightPostTag: Option[String] = None,
  boundaryScanner: Option[String] = None,   // chars, sentence, or word
  boundaryChars: Option[String] = None,     // defaults to .,!? \t\n
  boundaryMaxScan: Option[Int] = None,      // defaults to 20
  fragmenter: Option[String] = None,        // simple or span, Only valid for the plain highlighter

  // fuzzy search
  fuzzySearchSettings: FuzzySearchSettings = FuzzySearchSettings(),

  // deployment
  shards: Int = 5,
  replicas: Int = 0
)

case class FuzzySearchSettings(
  `type`: Option[String] = None,
  boost: Option[Double] = None,
  transpositions: Option[Boolean] = None,
  maxExpansions: Option[Int] = None,
  prefixLength: Option[Int] = None
)

/**
 * Settings for full-text search in hybrid queries.
 *
 * @param searchType Type of full-text search (match, match_phrase, multi_match, simple_query_string)
 * @param operator Boolean operator for terms: And requires all terms, Or requires any (default: Or). For
 *                 simple_query_string, the operator between the words with none between them (its default_operator)
 * @param fuzziness Fuzziness for typo tolerance: "AUTO", "0", "1", "2" (optional). Not for simple_query_string, which
 *                  has none for the whole query: a word gets it in the query itself (`word~1`)
 * @param prefixLength Minimum prefix length for fuzzy matching (optional)
 * @param maxExpansions Maximum number of fuzzy expansions (optional)
 * @param minimumShouldMatch Minimum number of terms that should match, e.g., "2", "75%" (optional)
 * @param analyzer Text analyzer to use (optional)
 * @param boost Boost factor for full-text score (optional)
 * @param simpleQueryString Settings of a simple_query_string search only (its operators, leniency)
 */
case class FullTextSearchSettings(
  searchType: FullTextSearchType.Value = FullTextSearchType.Match,
  operator: Option[FullTextOperator.Value] = None,
  fuzziness: Option[String] = None,
  prefixLength: Option[Int] = None,
  maxExpansions: Option[Int] = None,
  minimumShouldMatch: Option[String] = None,
  analyzer: Option[String] = None,
  boost: Option[Double] = None,
  simpleQueryString: SimpleQueryStringSettings = SimpleQueryStringSettings()
)

/**
 * Settings of a `simple_query_string` search ([[FullTextSearchType.SimpleQueryString]]).
 *
 * @param operators
 *   The operators a search expression may use (all by default). One left out isn't an operator: its characters are
 *   read as text. E.g. for expressions typed by end users, leave out `Prefix` and `Fuzzy`, whose `a*` and `word~2` can
 *   expand to many terms.
 * @param lenient
 *   Whether a value that doesn't fit a searched field's type, e.g. a word for a numeric field, matches nothing (the
 *   default) or fails the search. A malformed expression never fails: Elasticsearch ignores its invalid parts.
 */
case class SimpleQueryStringSettings(
  operators: Set[SimpleQueryStringOperator] = SimpleQueryStringOperator.values,
  lenient: Boolean = true
)

/**
 * An operator of a `simple_query_string` search expression.
 *
 * @param flag
 *   Its name among Elasticsearch's `flags`
 */
sealed abstract class SimpleQueryStringOperator(val flag: String)

object SimpleQueryStringOperator {
  case object And extends SimpleQueryStringOperator("AND")               // +
  case object Or extends SimpleQueryStringOperator("OR")                 // |
  case object Not extends SimpleQueryStringOperator("NOT")               // -
  case object Phrase extends SimpleQueryStringOperator("PHRASE")         // "..."
  case object Prefix extends SimpleQueryStringOperator("PREFIX")         // word*
  case object Precedence extends SimpleQueryStringOperator("PRECEDENCE") // (...)
  case object Escape extends SimpleQueryStringOperator("ESCAPE")         // \
  case object Whitespace extends SimpleQueryStringOperator("WHITESPACE") // whitespace separates the words
  case object Fuzzy extends SimpleQueryStringOperator("FUZZY")           // word~N
  case object Near extends SimpleQueryStringOperator("NEAR")             // "..."~N
  case object Slop extends SimpleQueryStringOperator("SLOP")             // "..."~N (the same as Near)

  // in the order the flags are listed in a query
  private[elastic] val ordered: Seq[SimpleQueryStringOperator] =
    Seq(And, Or, Not, Phrase, Prefix, Precedence, Escape, Whitespace, Fuzzy, Near, Slop)

  /** All the operators. */
  val values: Set[SimpleQueryStringOperator] = ordered.toSet
}

/**
 * Types of full-text search queries.
 */
object FullTextSearchType extends Enumeration {
  val Match = Value("match")              // Standard full-text search
  val MatchPhrase = Value("match_phrase") // Phrase matching (order matters)
  val MultiMatch = Value("multi_match")   // Search across multiple fields
  // A search expression over the fields, e.g. `dog | cat | "little person"`: | (or), + (and), - (not), "phrase",
  // (precedence), prefix*, word~N (fuzzy), "phrase"~N (slop); see SimpleQueryStringQuery
  val SimpleQueryString = Value("simple_query_string")
}

/**
 * Boolean operators for full-text search term matching.
 */
object FullTextOperator extends Enumeration {
  val And = Value("and") // All terms must match
  val Or = Value("or")   // Any term can match (default)
}

object RefreshPolicy extends Enumeration {
  val None = Value("none")
  val Immediate = Value("immediate")
  val WaitFor = Value("wait_for")
}

/**
 * Server-side `_source` filter applied during `get`. Whichever sets are non-empty
 * map to the corresponding ES `_source` include/exclude patterns so the excluded
 * fields never leave Elasticsearch.
 */
case class SourceFilter(
  includes: Set[String] = Set.empty,
  excludes: Set[String] = Set.empty
)