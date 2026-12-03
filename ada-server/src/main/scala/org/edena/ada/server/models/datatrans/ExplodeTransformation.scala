package org.edena.ada.server.models.datatrans

import java.util.Date

import org.edena.ada.server.models.ScheduledTime
import org.edena.ada.server.models.datatrans.DataSetTransformation._
import org.edena.core.field.FieldTypeId
import org.edena.core.store.StreamSpec
import org.edena.json.{EnumFormat, HasFormat}
import org.edena.store.json.BSONObjectIDFormat
import play.api.libs.json.{Format, Json}
import reactivemongo.api.bson.BSONObjectID
import org.edena.core.DefaultTypes.Seq

/**
  * A transformation turning the elements of array fields into the rows of a new data set: a row of the source gives a
  * row per element, with the element, its index and the copied fields of the source row, e.g. a document's diagnoses
  * to a row per diagnosis.
  *
  * Several arrays are exploded by the same index: the i-th row has the i-th element of each array, none of a shorter
  * one. An undefined array is empty, and a single value is an array of one element. An index whose elements are all
  * null gives no row. (Elasticsearch doesn't return a null inside an array read by a projection, so there the elements
  * after it move up a position, and arrays with nulls exploded together lose their alignment.)
  *
  * The element of a scalar array (e.g. a String array) is a field with the array's name, type, label and category (not
  * an array). The element of a Json array is an object, whose keys are fields named `keyPrefix` + the key, a nested
  * object's keys flattened as `key_nestedKey` (unless the key is declared as Json), and each character other than a
  * letter or a digit replaced by '_' (the key is then the field's label). Their types are inferred from the values,
  * unless declared in `jsonKeys`; the values are read and checked before the result is written. A string is a value
  * (only an empty one is undefined, not e.g. "NA" as in an import), and numbers 0 and 1 aren't booleans.
  *
  * @param arrayFieldNames the arrays exploded, by the same index
  * @param copyFieldNames the fields of a source row copied to each of its rows, e.g. a patient and a document id
  * @param keyPrefix the prefix of the names of the fields of a Json element's keys
  * @param jsonKeys keys of the Json elements with a declared type or label
  * @param onlyListedKeys keep only the keys in `jsonKeys`, otherwise all the keys of the elements
  * @param indexFieldName the field of the element's index in the array (from 0); by default `<the first array>_index`
  * @param parentIdFieldName if given, a field with the id of the source row (a String)
  * @param keepEmpty a source row whose arrays are all empty (or have only nulls) gives a row with only the copied fields
  *                  (and the parent id), otherwise none
  * @param maxElements only the first elements of a source row's arrays
  * @param categoryName the category of the fields of the Json elements' keys, the index and the parent id; created if
  *                     the data set has no category with this name
  * @param maxEnumValuesCount inference of a Json key's type: at most this many distinct values make an enum
  * @param minAvgValuesPerEnum inference of a Json key's type: an enum needs at least this many values per distinct one
  * @param minTextLength inference of a Json key's type: a string whose longest value has at least this many characters is
  *                      a Text
  */
case class ExplodeTransformation(
  _id: Option[BSONObjectID] = None,

  sourceDataSetId: String,
  arrayFieldNames: Seq[String],
  copyFieldNames: Seq[String] = Nil,
  keyPrefix: Option[String] = None,
  jsonKeys: Seq[ExplodeJsonKey] = Nil,
  onlyListedKeys: Boolean = false,
  indexFieldName: Option[String] = None,
  parentIdFieldName: Option[String] = None,
  keepEmpty: Boolean = false,
  maxElements: Option[Int] = None,
  categoryName: Option[String] = None,
  maxEnumValuesCount: Option[Int] = None,
  minAvgValuesPerEnum: Option[Double] = None,
  minTextLength: Option[Int] = None,

  resultDataSetSpec: ResultDataSetSpec,
  streamSpec: StreamSpec = StreamSpec(),
  scheduled: Boolean = false,
  scheduledTime: Option[ScheduledTime] = None,
  timeCreated: Date = new Date(),
  timeLastExecuted: Option[Date] = None
) extends DataSetTransformation {

  override val sourceDataSetIds = Seq(sourceDataSetId)

  override def copyCore(
    __id: Option[BSONObjectID],
    _timeCreated: Date,
    _timeLastExecuted: Option[Date],
    _scheduled: Boolean,
    _scheduledTime: Option[ScheduledTime]
  ) = copy(
    _id = __id,
    timeCreated = _timeCreated,
    timeLastExecuted = _timeLastExecuted,
    scheduled = _scheduled,
    scheduledTime = _scheduledTime
  )
}

/**
  * A key of the Json elements, e.g. a value that must stay a String, not inferred as an enum or a number.
  *
  * @param key the key, without the prefix (a nested one flattened, as `nestedObject_key`)
  * @param fieldType the type of the key's field (not an Enum); if none, it's inferred. A Json key keeps its object
  *                  whole (not flattened)
  * @param isArray with a `fieldType`, whether the field is an array
  * @param label the label of the key's field
  */
case class ExplodeJsonKey(
  key: String,
  fieldType: Option[FieldTypeId.Value] = None,
  isArray: Boolean = false,
  label: Option[String] = None
)

object ExplodeJsonKey {
  implicit val fieldTypeIdFormat: Format[FieldTypeId.Value] = EnumFormat(FieldTypeId)

  // a missing value takes its default
  implicit val format: Format[ExplodeJsonKey] = Json.using[Json.WithDefaultValues].format[ExplodeJsonKey]
}

object ExplodeTransformation extends HasFormat[ExplodeTransformation] {
  // a missing value takes its default
  val format = Json.using[Json.WithDefaultValues].format[ExplodeTransformation]
}
