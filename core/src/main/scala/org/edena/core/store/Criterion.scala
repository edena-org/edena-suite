package org.edena.core.store

import org.edena.core.DefaultTypes.Seq

/**
  * Criterion to search by, such as "equals", "in", "<", and ">".
  */
sealed trait Criterion {
  val fieldNames: Seq[String]

  /** The same criterion with its field names, and the paths of its nested criteria, changed by `fun`. */
  def mapFieldNames(fun: String => String): Criterion =
    this match {
      case c: EqualsCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: EqualsNullCriterion => c.copy(fieldName = fun(c.fieldName))
      case c: RegexEqualsCriterion => c.copy(fieldName = fun(c.fieldName))
      case c: RegexNotEqualsCriterion => c.copy(fieldName = fun(c.fieldName))
      case c: ContainsWordsCriterion => c.copy(fieldName = fun(c.fieldName))
      case c: NotEqualsCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: NotEqualsNullCriterion => c.copy(fieldName = fun(c.fieldName))
      case c: InCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: NotInCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: GreaterCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: GreaterEqualCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: LessCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case c: LessEqualCriterion[_] => c.copy(fieldName = fun(c.fieldName))
      case And(criteria) => And(criteria.map(_.mapFieldNames(fun)))
      case Or(criteria) => Or(criteria.map(_.mapFieldNames(fun)))
      case Not(criterion) => Not(criterion.mapFieldNames(fun))
      case NestedCriterion(path, criterion) => NestedCriterion(fun(path), criterion.mapFieldNames(fun))
      case NoCriterion => NoCriterion
    }
}

sealed trait ValueCriterion[+T] extends Criterion {
  val fieldName: String
  val value: T

  override val fieldNames = Seq(fieldName)
}

case class EqualsCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]
case class EqualsNullCriterion(fieldName: String) extends ValueCriterion[Unit] {
  override val value = ()
}

case class RegexEqualsCriterion(fieldName: String, value: String) extends ValueCriterion[String]

/**
  * All the (whitespace-separated) words of `value` must occur in the field's value, case-insensitively. Stores with
  * full-text indexing (Elasticsearch Text fields) match whole analyzed words, the other stores plain substrings.
  */
case class ContainsWordsCriterion(fieldName: String, value: String) extends ValueCriterion[String] {
  def words: Seq[String] = ContainsWordsCriterion.words(value)
}

object ContainsWordsCriterion {

  def words(text: String): Seq[String] =
    text.trim.split("\\s+").toList.filter(_.nonEmpty)

  /**
    * Regex (to be applied case-insensitively) matching a text that contains all the given words as substrings (in any
    * order), e.g. `^(?=[\s\S]*foo)(?=[\s\S]*bar)`. Works for both PCRE (Mongo) and Java regexes.
    */
  def toRegex(words: Seq[String]): String =
    words.map(word => s"(?=[\\s\\S]*${escapeRegex(word)})").mkString("^", "", "")

  def escapeRegex(text: String): String =
    text.flatMap { char =>
      if (regexSpecialChars.contains(char)) s"\\$char" else char.toString
    }

  private val regexSpecialChars = "\\^$.|?*+()[]{}".toSet
}
case class RegexNotEqualsCriterion(fieldName: String, value: String) extends ValueCriterion[String]
case class NotEqualsCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]
case class NotEqualsNullCriterion(fieldName: String) extends ValueCriterion[Unit] {
  override val value = ()
}

case class InCriterion[V](fieldName: String, value: Seq[V]) extends ValueCriterion[Seq[V]]
case class NotInCriterion[V](fieldName: String, value: Seq[V]) extends ValueCriterion[Seq[V]]
case class GreaterCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]
case class GreaterEqualCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]
case class LessCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]
case class LessEqualCriterion[T](fieldName: String, value: T) extends ValueCriterion[T]

case class And(criteria: Seq[Criterion] = Nil) extends Criterion {
  override val fieldNames = criteria.flatMap(_.fieldNames)
}

case class Or(criteria: Seq[Criterion] = Nil) extends Criterion {
  override val fieldNames = criteria.flatMap(_.fieldNames)
}

/**
  * Matches the items that `criterion` doesn't match, incl. those without a value of its fields. The negation of no
  * condition ([[NoCriterion]], an empty `And` / `Or`) matches nothing.
  *
  * On a field of a nested list it differs from the negative criteria: `Not("items.code" #== "x")` matches if no item has
  * the code (or there are no items), whereas on Elasticsearch `"items.code" #!= "x"` matches if some item has another.
  */
case class Not(criterion: Criterion) extends Criterion {
  override val fieldNames = criterion.fieldNames
}

/**
  * A single item of the nested list at `path` matches the whole `criterion`, whereas e.g. an `And` of conditions on the
  * list's fields also matches if different items satisfy them. With no condition ([[NoCriterion]]): the list has an item.
  *
  * The names of the fields (and the paths of the nested criteria) inside are full, e.g. `items.code` for the path `items`,
  * and must be under the path: an item doesn't see the other fields, so a condition on them could never match.
  */
case class NestedCriterion(path: String, criterion: Criterion) extends Criterion {

  {
    val outside = NestedCriterion.namesOutside(path, criterion)
    require(
      outside.isEmpty,
      s"A nested criterion on '$path' can have only conditions on the fields under '$path.', but got: ${outside.mkString(", ")}."
    )
  }

  // with no condition, at least the path (e.g. for a check that the fields exist)
  override val fieldNames =
    if (criterion.fieldNames.nonEmpty) criterion.fieldNames else Seq(path)
}

object NestedCriterion {

  private def namesOutside(path: String, criterion: Criterion): Seq[String] =
    criterion match {
      case And(criteria) => criteria.flatMap(namesOutside(path, _))
      case Or(criteria) => criteria.flatMap(namesOutside(path, _))
      case Not(criterion) => namesOutside(path, criterion)
      // its own content is under its path
      case NestedCriterion(innerPath, _) => Seq(innerPath).filterNot(_.startsWith(path + "."))
      case NoCriterion => Nil
      case c: ValueCriterion[_] => Seq(c.fieldName).filterNot(_.startsWith(path + "."))
    }
}

object And_ {
  def apply(criteria: Criterion*) = And(criteria.toSeq)
}

object Or_ {
  def apply(criteria: Criterion*) = Or(criteria.toSeq)
}

object NoCriterion extends Criterion {
  override val fieldNames = Nil
}

object Criterion {

  implicit class Infix(val fieldName: String) extends AnyVal {

    def #==[T](value: T) = EqualsCriterion(fieldName, value)
    def #=@[T] = EqualsNullCriterion(fieldName)

    def #!=[T](value: T) = NotEqualsCriterion(fieldName, value)
    def #!@[T] = NotEqualsNullCriterion(fieldName)

    def #~(value: String) = RegexEqualsCriterion(fieldName, value)
    def #!~(value: String) = RegexNotEqualsCriterion(fieldName, value)

    def #->[V](value: Seq[V]) = InCriterion(fieldName, value)
    def #!->[V](value: Seq[V]) = NotInCriterion(fieldName, value)

    def #>[T](value: T) = GreaterCriterion(fieldName, value)
    def #>=[T](value: T) = GreaterEqualCriterion(fieldName, value)

    def #<[T](value: T) = LessCriterion(fieldName, value)
    def #<=[T](value: T) = LessEqualCriterion(fieldName, value)
  }

  implicit class OperatorInfix(val criterion: Criterion) extends AnyVal {
    def AND(criterion2: Criterion) = And_(criterion, criterion2)

    def AND(criterion2: Option[Criterion]): Criterion =
      criterion2.map(criterion AND _).getOrElse(criterion)

    def OR(criterion2: Criterion) = Or_(criterion, criterion2)

    def OR(criterion2: Option[Criterion]): Criterion =
      criterion2.map(criterion OR _).getOrElse(criterion)
  }
}