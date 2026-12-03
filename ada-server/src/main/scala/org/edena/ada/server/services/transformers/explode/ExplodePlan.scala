package org.edena.ada.server.services.transformers.explode

import java.util.concurrent.atomic.AtomicInteger

import org.edena.ada.server.AdaException
import org.edena.ada.server.field.{FieldType, FieldTypeFactory, FieldTypeHelper}
import org.edena.ada.server.models.Field
import org.edena.ada.server.models.datatrans.ExplodeTransformation
import org.edena.core.field.{FieldTypeId, FieldTypeSpec}
import org.edena.core.util.nonAlphanumericToUnderscore
import org.edena.store.elastic.json.ElasticBSONIDUtil
import org.edena.store.json.JsObjectIdentity
import play.api.libs.json.{JsArray, JsBoolean, JsNull, JsNumber, JsObject, JsString, JsValue, Json}
import reactivemongo.api.bson.BSONObjectID

import scala.util.control.NonFatal
import org.edena.core.DefaultTypes.Seq

/**
  * An explode transformation resolved against the source dictionary: the arrays, the copied fields and the names of
  * the added fields. The fields of the Json elements' keys need the keys' types, which may be inferred from the data,
  * so the result rows come from `rows`, given the types.
  *
  * @param arrayFields the exploded arrays (at most one Json array)
  * @param copyFields the fields copied from a source row
  * @param indexFieldName the field of an element's index
  */
private[transformers] final class ExplodePlan(
  spec: ExplodeTransformation,
  val arrayFields: Seq[Field],
  val copyFields: Seq[Field],
  val indexFieldName: String
) {
  import ExplodePlan._

  val jsonArrayField: Option[Field] = arrayFields.find(_.fieldType == FieldTypeId.Json)
  private val jsonArrayFieldName = jsonArrayField.map(_.name)

  private val listedKeyNames = spec.jsonKeys.map(_.key)
  private val listedKeyMap = spec.jsonKeys.map(jsonKey => (jsonKey.key, jsonKey)).toMap

  // the keys with a declared type, and the (non-array) Json ones, whose objects aren't flattened
  private val declaredTypes: Seq[(String, FieldType[_])] = spec.jsonKeys.flatMap(jsonKey =>
    jsonKey.fieldType.map(fieldType => (jsonKey.key, fieldTypeFactory(FieldTypeSpec(fieldType, jsonKey.isArray))))
  )
  private val declaredTypeMap = declaredTypes.toMap
  private val wholeObjectKeys = spec.jsonKeys.filter(jsonKey => jsonKey.fieldType.contains(FieldTypeId.Json) && !jsonKey.isArray).map(_.key).toSet

  // the source fields read: the copied fields, the arrays and the id (for the parent id)
  val projection: Seq[String] =
    (copyFields.map(_.name) ++ arrayFields.map(_.name) ++ spec.parentIdFieldName.map(_ => idName)).distinct

  // the keys must be read from the data if not only the listed ones are kept
  val findsKeys: Boolean = jsonArrayField.isDefined && !spec.onlyListedKeys

  /**
    * The keys of the Json elements: the listed ones, then (unless only those are kept) the other found ones.
    */
  def keys(foundKeys: Seq[String]): Seq[String] =
    if (jsonArrayField.isEmpty) Nil
    else if (spec.onlyListedKeys) listedKeyNames
    else (listedKeyNames ++ foundKeys).distinct

  // the declared type of a key, if any
  def declaredType(key: String): Option[FieldType[_]] = declaredTypeMap.get(key)

  def hasDeclaredTypes: Boolean = declaredTypes.nonEmpty

  /**
    * The Json elements of a row (the kept ones, as many as the result rows at most), their nested objects flattened.
    *
    * @throws AdaException if an element isn't an object, or two of its keys are the same once flattened
    */
  def jsonElements(row: JsObject): Seq[JsObject] =
    jsonArrayField.toSeq.flatMap { field =>
      keptElements(elementsOf(row, field.name)).flatMap(jsonElement(field.name, _))
    }

  /**
    * Checks the values of the keys with a declared type in a (flattened) Json element.
    *
    * @throws AdaException if a value isn't valid for its key's type
    */
  def checkDeclaredValues(element: JsObject): Unit =
    jsonArrayFieldName.foreach { arrayFieldName =>
      declaredTypes.foreach { case (key, fieldType) => storedValue(arrayFieldName, key, fieldType, element) }
    }

  private def keptElements(elements: IndexedSeq[JsValue]) =
    spec.maxElements.fold(elements)(elements.take)

  /**
    * The result rows and fields, given the types of the Json elements' keys.
    *
    * @param keyTypes the keys (as `keys` gives them) and their types
    * @param categoryId the category of the added fields (the keys', the index and the parent id)
    * @throws AdaException if two result fields have the same name
    */
  def rows(
    keyTypes: Seq[(String, FieldType[_])],
    categoryId: Option[BSONObjectID]
  ): ExplodeRows = {
    val keyFields = keyTypes.map { case (key, fieldType) =>
      val typeSpec = fieldType.spec
      val name = keyFieldName(key)
      val listedLabel = listedKeyMap.get(key).flatMap(_.label).map(_.trim).filter(_.nonEmpty)

      val field = Field(
        name,
        // a key changed to be a field name as its label
        listedLabel.orElse(Some(key).filter(_ => name != rawKeyFieldName(key))),
        typeSpec.fieldType,
        typeSpec.isArray,
        typeSpec.enumValues.map { case (enumKey, enumLabel) => (enumKey.toString, enumLabel) },
        categoryId = categoryId
      )
      new ExplodeKeyField(key, field, fieldType)
    }

    checkNames(keyFields.map(_.field.name))

    val elementFields = arrayFields.flatMap { field =>
      if (jsonArrayFieldName.contains(field.name)) keyFields.map(_.field) else Seq(field.copy(isArray = false))
    }

    val addedFields =
      Field(indexFieldName, fieldType = FieldTypeId.Integer, categoryId = categoryId) +:
        spec.parentIdFieldName.map(name => Field(name, fieldType = FieldTypeId.String, categoryId = categoryId)).toSeq

    new ExplodeRows(
      copyFields ++ elementFields ++ addedFields,
      keyFields.map(_.field.name) ++ addedFields.map(_.name),
      row => resultRows(row, keyFields)
    )
  }

  // the rows of a source row: one per index with an element (not null)
  private def resultRows(
    row: JsObject,
    keyFields: Seq[ExplodeKeyField]
  ): ExplodeRowsOfRow = {
    val arrayElements = arrayFields.map(field => elementsOf(row, field.name))
    val lengths = arrayElements.map(_.size)
    val length = lengths.max
    val keptLength = spec.maxElements.fold(length)(math.min(length, _))

    val copiedValues = copyFields.flatMap(field => row.value.get(field.name).map((field.name, _)))
    val parentIdValue = spec.parentIdFieldName.flatMap(name => JsObjectIdentity.of(row).map(id => (name, JsString(id.stringify))))

    def elementValues(field: Field, element: JsValue): Seq[(String, JsValue)] =
      if (jsonArrayFieldName.contains(field.name))
        jsonElement(field.name, element).toSeq.flatMap { flatElement =>
          keyFields.flatMap(keyField => storedValue(field.name, keyField.key, keyField.fieldType, flatElement).map((keyField.field.name, _)))
        }
      else
        Seq((field.name, element))

    val elementRows = (0 until keptLength).flatMap { index =>
      val elements = arrayElements.map(_.lift(index).getOrElse(JsNull))

      if (elements.forall(_ == JsNull))
        None
      else {
        val values = arrayFields.zip(elements).flatMap { case (field, element) =>
          if (element == JsNull) Nil else elementValues(field, element)
        }
        Some(JsObject(copiedValues ++ values ++ Seq((indexFieldName, JsNumber(index))) ++ parentIdValue))
      }
    }

    val rows =
      if (elementRows.isEmpty && spec.keepEmpty) Seq(JsObject(copiedValues ++ parentIdValue)) else elementRows

    ExplodeRowsOfRow(rows, lengthsDiffer = lengths.distinct.size > 1, cut = keptLength < length)
  }

  // a Json element with its nested objects flattened (except the keys declared as Json), none if null
  private def jsonElement(
    arrayFieldName: String,
    element: JsValue
  ): Option[JsObject] =
    element match {
      case JsNull => None

      case element: JsObject =>
        val keyValues = flatten(element, None)
        val keys = keyValues.map(_._1)
        val repeatedKeys = keys.diff(keys.distinct).distinct

        if (repeatedKeys.nonEmpty)
          throw new AdaException(
            s"An element of the Json array '$arrayFieldName' has the key(s) ${repeatedKeys.mkString(", ")} twice, once its " +
              s"nested objects are flattened (their keys joined by '$nestedKeyDelimiter'): ${Json.stringify(element).take(200)}"
          )

        Some(JsObject(keyValues))

      case _ =>
        throw new AdaException(
          s"An element of the Json array '$arrayFieldName' isn't an object: ${Json.stringify(element).take(200)}"
        )
    }

  private def flatten(
    json: JsObject,
    prefix: Option[String]
  ): Seq[(String, JsValue)] =
    json.fields.toSeq.flatMap { case (key, value) =>
      val path = prefix.fold(key)(_ + nestedKeyDelimiter + key)

      value match {
        case nested: JsObject if !wholeObjectKeys.contains(path) => flatten(nested, Some(path))
        case _ => Seq((path, value))
      }
    }

  private def rawKeyFieldName(key: String) = spec.keyPrefix.getOrElse("") + key

  // the prefixed key with each character other than a letter or a digit (ASCII) replaced by '_', as imports do
  private def keyFieldName(key: String) = nonAlphanumericToUnderscore(rawKeyFieldName(key))

  // the names of the result fields must be distinct (given the names of the keys' fields)
  private def checkNames(keyFieldNames: Seq[String]): Unit = {
    val names =
      copyFields.map(_.name) ++
        arrayFields.map(_.name).filterNot(jsonArrayFieldName.contains) ++
        keyFieldNames ++
        Seq(indexFieldName) ++
        spec.parentIdFieldName

    names.find(reservedNames.contains).foreach { name =>
      throw new AdaException(s"'$name' can't be a result field (a key of the Json elements, the index or the parent id).")
    }
    check(!names.exists(_.trim.isEmpty), "A result field has an empty name (a key of the Json elements with no prefix?).")

    val duplicateNames = names.diff(names.distinct).distinct
    check(
      duplicateNames.isEmpty,
      s"Several result fields would have the name(s) ${duplicateNames.mkString(", ")} (a copied field, an array, a key " +
        "of the Json elements, the index or the parent id); set a key prefix or another name, or list only the keys to keep."
    )
  }
}

/**
  * The result rows: the fields and the rows of a source row.
  *
  * @param categoryFieldNames the fields taking the transformation's category (the keys', the index and the parent id)
  */
private[transformers] final class ExplodeRows(
  val fields: Seq[Field],
  val categoryFieldNames: Seq[String],
  rowsOf: JsObject => ExplodeRowsOfRow
) {
  // the source rows, the result rows, the source rows whose arrays have different lengths, the source rows with
  // elements over the max
  val sourceRowCount = new AtomicInteger()
  val rowCount = new AtomicInteger()
  val lengthsDifferCount = new AtomicInteger()
  val cutCount = new AtomicInteger()

  /**
    * @throws AdaException if a Json element isn't an object or a key's value isn't valid for the key's type
    */
  def apply(row: JsObject): Seq[JsObject] = {
    val result = rowsOf(row)

    sourceRowCount.incrementAndGet()
    rowCount.addAndGet(result.rows.size)
    if (result.lengthsDiffer) lengthsDifferCount.incrementAndGet()
    if (result.cut) cutCount.incrementAndGet()

    result.rows
  }
}

private[transformers] case class ExplodeRowsOfRow(
  rows: Seq[JsObject],
  lengthsDiffer: Boolean,
  cut: Boolean
)

// a key of the Json elements with its field and type
private[explode] final class ExplodeKeyField(
  val key: String,
  val field: Field,
  val fieldType: FieldType[_]
)

private[transformers] object ExplodePlan {

  private val idName = JsObjectIdentity.name

  // the row id, and its name in Elasticsearch
  private val reservedNames = Set(idName, ElasticBSONIDUtil.storedIdName)

  // the delimiter of the keys of a nested object in a flattened key
  val nestedKeyDelimiter = "_"

  /**
    * The types of the Json elements' keys, declared and inferred: a string is a value (only an empty one is undefined,
    * not "na" or "null" as in an import), and 0 / 1 are numbers, not booleans.
    */
  val fieldTypeFactory: FieldTypeFactory = FieldTypeHelper.fieldTypeFactory(nullAliases = Set(""), booleanIncludeNumbers = false)

  private val stringType = fieldTypeFactory.stringScalar

  // a declared type of a key can't be one whose values need more than the type
  private val undeclarableTypes = Set(FieldTypeId.Enum, FieldTypeId.Null)

  /**
    * @throws AdaException if the spec isn't valid for the dictionary (the message says why)
    */
  def apply(
    spec: ExplodeTransformation,
    dictionary: Traversable[Field]
  ): ExplodePlan = {
    val nameFieldMap = dictionary.map(field => (field.name, field)).toMap

    def fieldOf(name: String, usage: String) =
      nameFieldMap.getOrElse(name, throw new AdaException(s"$usage: the field '$name' not found in the data set."))

    // arrays
    check(spec.arrayFieldNames.nonEmpty, "No array field given.")
    checkNoDuplicates("array field", spec.arrayFieldNames)

    val arrayFields = spec.arrayFieldNames.map { name =>
      val field = fieldOf(name, "Array")
      check(field.isArray, s"Array: the field '$name' isn't an array.")
      field
    }

    val jsonArrayNames = arrayFields.filter(_.fieldType == FieldTypeId.Json).map(_.name)
    check(
      jsonArrayNames.size <= 1,
      s"Only one Json array can be exploded (with any scalar arrays), not ${jsonArrayNames.mkString(", ")}."
    )

    // copied fields
    checkNoDuplicates("copied field", spec.copyFieldNames)

    val copyFields = spec.copyFieldNames.map { name =>
      check(name != idName, s"Copy: '$idName' can't be copied (a row gets a new id), see the parent id.")
      check(!spec.arrayFieldNames.contains(name), s"Copy: the field '$name' is an exploded array.")
      fieldOf(name, "Copy")
    }

    // keys of the Json elements
    checkNoDuplicates("Json key", spec.jsonKeys.map(_.key))
    check(spec.jsonKeys.isEmpty || jsonArrayNames.nonEmpty, "Json keys given, but no Json array.")
    check(!spec.onlyListedKeys || spec.jsonKeys.nonEmpty, "Only the listed Json keys are kept, but none is listed.")

    spec.jsonKeys.foreach { jsonKey =>
      check(jsonKey.key.nonEmpty, "A Json key is empty.")
      jsonKey.fieldType.foreach { fieldType =>
        check(!undeclarableTypes.contains(fieldType), s"The Json key '${jsonKey.key}': the type $fieldType can't be declared (only inferred).")
      }
      check(jsonKey.fieldType.isDefined || !jsonKey.isArray, s"The Json key '${jsonKey.key}': an array needs a type.")
    }

    // other settings
    spec.maxElements.foreach(max => check(max >= 1, s"The max number of elements must be at least 1, not $max."))
    spec.indexFieldName.foreach(name => check(name.trim.nonEmpty, "The index field's name is empty."))
    spec.parentIdFieldName.foreach(name => check(name.trim.nonEmpty, "The parent id field's name is empty."))
    spec.keyPrefix.foreach(prefix => check(prefix.trim.nonEmpty, "The key prefix is empty."))

    val indexFieldName = spec.indexFieldName.getOrElse(s"${spec.arrayFieldNames.head}_index")

    val plan = new ExplodePlan(spec, arrayFields, copyFields, indexFieldName)

    // the names known so far
    plan.checkNames(spec.jsonKeys.map(jsonKey => plan.keyFieldName(jsonKey.key)))

    plan
  }

  // the elements of an array field's value: an undefined value has none, a single value is one
  private def elementsOf(
    row: JsObject,
    fieldName: String
  ): IndexedSeq[JsValue] =
    row.value.get(fieldName) match {
      case None | Some(JsNull) => IndexedSeq()
      case Some(JsArray(elements)) => elements.toIndexedSeq
      case Some(value) => IndexedSeq(value)
    }

  // the stored value of a key in a (flattened) element, none if undefined
  private def storedValue(
    arrayFieldName: String,
    key: String,
    fieldType: FieldType[_],
    element: JsObject
  ): Option[JsValue] =
    element.value.get(key).filter(_ != JsNull).flatMap { value =>
      try {
        Some(toStoredJson(fieldType, value)).filter(_ != JsNull)
      } catch {
        case NonFatal(e) =>
          val typeSpec = fieldType.spec
          throw new AdaException(
            s"The value ${Json.stringify(value).take(200)} of the key '$key' of '$arrayFieldName' isn't a valid " +
              s"${typeSpec.fieldType}${if (typeSpec.isArray) " array" else ""}: ${e.getMessage}"
          )
      }
    }

  private def toStoredJson[T](
    fieldType: FieldType[T],
    json: JsValue
  ): JsValue = {
    // an enum's labels were inferred from the values as strings (a number's or a boolean's too)
    val displayJson = if (fieldType.spec.fieldType == FieldTypeId.Enum) toStringJson(json) else json
    fieldType.valueToJson(fieldType.displayJsonToValue(displayJson))
  }

  private def toStringJson(json: JsValue): JsValue =
    json match {
      case JsArray(elements) => JsArray(elements.map(toStringJson))
      case _: JsNumber | _: JsBoolean => stringType.displayJsonToValue(json).map(JsString(_)).getOrElse(JsNull)
      case _ => json
    }

  private def checkNoDuplicates(kind: String, names: Seq[String]): Unit = {
    val duplicateNames = names.diff(names.distinct).distinct
    check(duplicateNames.isEmpty, s"Duplicate $kind(s): ${duplicateNames.mkString(", ")}.")
  }

  private def check(condition: Boolean, message: => String): Unit =
    if (!condition) throw new AdaException(message)
}
