package org.edena.ada.server.services.transformers

import akka.stream.scaladsl.Sink
import org.edena.ada.server.AdaException
import org.edena.ada.server.dataaccess.dataset.DataSetAccessor
import org.edena.ada.server.field.{FieldType, FieldTypeHelper}
import org.edena.ada.server.field.inference.FieldTypeInferrerFactory
import org.edena.ada.server.models.datatrans.ExplodeTransformation
import org.edena.ada.server.services.transformers.explode.ExplodePlan
import org.edena.core.calc.CalculatorHelper.RunExt
import org.edena.core.calc.impl.MultiAdapterCalc
import org.edena.store.json.{BSONObjectIDFormat, JsObjectIdentity}
import play.api.libs.json.{JsReadable, Json}

import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import org.edena.core.DefaultTypes.Seq

/**
  * Transformer turning the elements of array fields into the rows of a new data set, see [[ExplodeTransformation]].
  *
  * The source is read (only the fields used) up to three times: for the keys of the Json elements (unless only the
  * listed ones are kept), for the types of the keys not declared (inferred) and a check of the declared ones' values,
  * and for the rows, which are exploded as they're saved. So the Json elements are checked before the result data set
  * is replaced. The result dictionary consists of the copied fields, the elements' fields, the index and the parent id.
  */
private class ExplodeTransformer extends AbstractDataSetTransformer[ExplodeTransformation] {

  private val idName = JsObjectIdentity.name

  override def runAsFuture(spec: ExplodeTransformation) =
    for {
      _ <- if (spec.resultDataSetId == spec.sourceDataSetId)
        Future.failed(new AdaException("The result data set of an explode must be a new one (not the source)."))
      else
        Future.unit

      sourceDsa <- dsaWithNoDataCheck(spec.sourceDataSetId)

      dictionary <- sourceDsa.fieldStore.find()

      plan = ExplodePlan(spec, dictionary)

      foundKeys <- if (plan.findsKeys) findKeys(sourceDsa, plan) else Future.successful(Nil)

      keys = plan.keys(foundKeys)

      inferredTypes <- inferTypesAndCheck(sourceDsa, plan, keys.filter(plan.declaredType(_).isEmpty), spec)

      keyTypes = keys.map(key => (key, plan.declaredType(key).getOrElse(inferredTypes(key))))

      sourceCategories <- sourceDsa.categoryStore.find()

      categoryName = spec.categoryName.map(_.trim).filter(_.nonEmpty)

      // a source category (its id is replaced in the result), or a new one, created below
      sourceCategoryId = categoryName.flatMap(name => sourceCategories.find(_.name == name).flatMap(_._id))

      rows = plan.rows(keyTypes, sourceCategoryId)

      inputSource <- sourceDsa.dataSetStore.findAsStream(projection = plan.projection)

      _ <- dataSetService.saveDerivedDataSet(
        sourceDsa,
        spec.resultDataSetSpec,
        inputSource.mapConcat(rows(_)).map(_ ++ Json.obj(idName -> JsObjectIdentity.next)),
        rows.fields,
        spec.streamSpec,
        saveViewsAndFiltersFlag = false,
        onlyReferencedCategories = true
      )

      _ <- saveNewCategories(
        spec.resultDataSetId,
        categoryName.filter(_ => sourceCategoryId.isEmpty).map(name => rows.categoryFieldNames.map((_, name)).toMap).getOrElse(Map())
      )
    } yield {
      val lengthsDiffer = rows.lengthsDifferCount.get
      val cut = rows.cutCount.get

      messageLogger.info(
        s"Exploded ${rows.sourceRowCount.get} rows of '${spec.sourceDataSetId}' into ${rows.rowCount.get} rows of '${spec.resultDataSetId}'." +
          (if (lengthsDiffer > 0) s" $lengthsDiffer rows had arrays of different lengths." else "") +
          (if (cut > 0) s" $cut rows had more than ${spec.maxElements.getOrElse("")} elements, the others were skipped." else "")
      )
    }

  // the keys of the Json elements, in the order they first occur
  private def findKeys(
    sourceDsa: DataSetAccessor,
    plan: ExplodePlan
  ): Future[Seq[String]] =
    for {
      source <- sourceDsa.dataSetStore.findAsStream(projection = plan.jsonArrayField.map(_.name).toSeq)

      keys <- source.runFold(mutable.LinkedHashSet[String]()) { (keys, row) =>
        plan.jsonElements(row).foreach(element => keys ++= element.fields.map(_._1))
        keys
      }
    } yield
      keys.toSeq

  // the types of the keys inferred from their values in the Json elements, which are checked (before anything is
  // written) to be objects with valid values of the declared types
  private def inferTypesAndCheck(
    sourceDsa: DataSetAccessor,
    plan: ExplodePlan,
    keys: Seq[String],
    spec: ExplodeTransformation
  ): Future[Map[String, FieldType[_]]] =
    if (plan.jsonArrayField.isEmpty || (keys.isEmpty && !plan.hasDeclaredTypes))
      Future.successful(Map())
    else
      for {
        source <- sourceDsa.dataSetStore.findAsStream(projection = plan.jsonArrayField.map(_.name).toSeq)

        elements = source.mapConcat(plan.jsonElements).map { element =>
          plan.checkDeclaredValues(element)
          element
        }

        fieldTypes <-
          if (keys.isEmpty)
            elements.runWith(Sink.ignore).map(_ => Nil)
          else {
            val inferrer = new FieldTypeInferrerFactory(
              ExplodePlan.fieldTypeFactory,
              spec.maxEnumValuesCount.getOrElse(FieldTypeHelper.maxEnumValuesCount),
              spec.minAvgValuesPerEnum.getOrElse(FieldTypeHelper.minAvgValuesPerEnum),
              FieldTypeHelper.arrayDelimiter,
              spec.minTextLength.getOrElse(FieldTypeHelper.minTextLength)
            ).ofJson

            MultiAdapterCalc(inferrer, Some(keys.size)).runFlow((), ())(
              elements.map(element => keys.map(key => (element \ key): JsReadable))
            )
          }
      } yield
        keys.zip(fieldTypes).toMap

  override protected def execInternal(spec: ExplodeTransformation) = ??? // not called
}
