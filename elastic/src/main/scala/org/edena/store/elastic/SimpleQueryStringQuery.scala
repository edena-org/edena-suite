package org.edena.store.elastic

import com.sksamuel.elastic4s.json.{XContentBuilder, XContentFactory}
import com.sksamuel.elastic4s.requests.searches.queries.CustomQuery

/**
 * Elasticsearch's `simple_query_string` query: a search expression with operators, e.g. `dog | cat | "little person"`.
 *
 * Written here rather than with elastic4s' `SimpleStringQuery`, which has no `boost`, `fuzzy_prefix_length` or
 * `fuzzy_max_expansions`. `simple_query_string` has no regular expressions.
 *
 * @param fields
 *   The fields to search; none means the index's `index.query.default_field` (all eligible fields by default)
 * @param operators
 *   The operators the expression may use (the query's `flags`); the others' characters are read as text
 * @param lenient
 *   Whether a value that doesn't fit a field's type, e.g. a word for a numeric field, matches nothing instead of
 *   failing the search
 * @param defaultOperator
 *   The operator between the words with none between them: `and` or `or` (Elasticsearch's default)
 */
private[elastic] case class SimpleQueryStringQuery(
  query: String,
  fields: Seq[String] = Nil,
  operators: Set[SimpleQueryStringOperator] = SimpleQueryStringOperator.values,
  lenient: Boolean = true,
  defaultOperator: Option[String] = None,
  analyzer: Option[String] = None,
  minimumShouldMatch: Option[String] = None,
  fuzzyPrefixLength: Option[Int] = None,
  fuzzyMaxExpansions: Option[Int] = None,
  boost: Option[Double] = None
) extends CustomQuery {

  override def buildQueryBody(): XContentBuilder = {
    val builder = XContentFactory.jsonBuilder().startObject("simple_query_string")

    builder.field("query", query)
    if (fields.nonEmpty) builder.array("fields", fields.toArray)
    builder.field("flags", flags)
    builder.field("lenient", lenient)
    defaultOperator.foreach(builder.field("default_operator", _))
    analyzer.foreach(builder.field("analyzer", _))
    minimumShouldMatch.foreach(builder.field("minimum_should_match", _))
    fuzzyPrefixLength.foreach(builder.field("fuzzy_prefix_length", _))
    fuzzyMaxExpansions.foreach(builder.field("fuzzy_max_expansions", _))
    boost.foreach(builder.field("boost", _))

    builder.endObject().endObject()
  }

  // the operators by name (rather than ALL, so a future one isn't enabled unnoticed), in their declared order
  private[elastic] def flags: String =
    if (operators.isEmpty) "NONE" else SimpleQueryStringOperator.ordered.filter(operators).map(_.flag).mkString("|")
}
