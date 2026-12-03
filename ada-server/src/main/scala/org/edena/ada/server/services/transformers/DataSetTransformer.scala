package org.edena.ada.server.services.transformers

import akka.actor.ActorSystem
import akka.stream.Materializer
import akka.stream.scaladsl.Source

import javax.inject.Inject
import org.edena.ada.server.AdaException
import org.edena.ada.server.field.FieldTypeHelper
import org.edena.ada.server.models._
import org.edena.ada.server.models.DataSetFormattersAndIds.FieldIdentity
import org.edena.ada.server.dataaccess.StoreTypes._
import org.edena.core.store.Criterion._
import org.edena.ada.server.dataaccess.dataset.{DataSetAccessor, DataSetAccessorFactory}
import org.edena.ada.server.services.DataSetService
import org.edena.ada.server.util.MessageLogger
import org.edena.ada.server.models.datatrans.{DataSetMetaTransformation, DataSetTransformation, ResultDataSetSpec}
import org.slf4j.LoggerFactory
import play.api.libs.json.JsObject

import scala.reflect.runtime.universe.TypeTag
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import org.edena.core.DefaultTypes.Seq

trait DataSetTransformer[T <: DataSetTransformation] extends DataSetMetaTransformer[T]

// services and helpers shared by data set transformers
private[transformers] abstract class DataSetTransformerBase[T <: DataSetTransformation](implicit val typeTag: TypeTag[T]) extends DataSetTransformer[T] {

  @Inject var messageRepo: MessageStore = _
  @Inject var dataSetService: DataSetService = _
  @Inject var dsaf: DataSetAccessorFactory = _

  @Inject implicit var actorSystem: ActorSystem = _
  @Inject implicit var materializer: Materializer = _

  protected val logger = LoggerFactory getLogger getClass.getName
  protected lazy val messageLogger = MessageLogger(logger, messageRepo)

  protected val defaultFti = FieldTypeHelper.fieldTypeInferrer
  protected val ftf = FieldTypeHelper.fieldTypeFactory()
  protected val defaultCharset = "UTF-8"

  protected def dsaWithNoDataCheck(dataSetId: String): Future[DataSetAccessor] =
    for {
      dsa <- dsaf.getOrError(dataSetId)

      count <- dsa.dataSetStore.count()
    } yield {
      if (count == 0)
        throw new AdaException(s"Won't perform a transformation because the data set '${dataSetId}' is empty.")
      dsa
    }

  /**
    * Creates categories in a data set and sets them to its fields.
    *
    * @param fieldCategoryNames the names of the fields and of their (new) categories
    */
  protected def saveNewCategories(
    dataSetId: String,
    fieldCategoryNames: Map[String, String]
  ): Future[Unit] =
    if (fieldCategoryNames.isEmpty)
      Future.unit
    else
      for {
        dsa <- dsaf.getOrError(dataSetId)

        categoryNames = fieldCategoryNames.values.toSeq.distinct

        categoryIds <- dsa.categoryStore.save(categoryNames.map(new Category(_)))

        categoryNameIdMap = categoryNames.zip(categoryIds.toSeq).toMap

        fields <- dsa.fieldStore.find(FieldIdentity.name #-> fieldCategoryNames.keys.toSeq)

        _ <- dsa.fieldStore.update(
          fields.map(field => field.copy(categoryId = fieldCategoryNames.get(field.name).flatMap(categoryNameIdMap.get)))
        )
      } yield
        ()
}

// a transformer whose result (a dictionary and a stream of records produced by `execInternal`) is saved as a new data set
private[transformers] abstract class AbstractDataSetTransformer[T <: DataSetTransformation: TypeTag] extends DataSetTransformerBase[T] {

  override def runAsFuture(spec: T) =
    execInternal(spec).flatMap { case (sourceDsa, fields, inputSource, saveViewsAndFiltersFlag) =>
      dataSetService.saveDerivedDataSet(
        sourceDsa,
        spec.resultDataSetSpec,
        inputSource,
        fields,
        spec.streamSpec,
        saveViewsAndFiltersFlag
      )
    }

  protected def execInternal(spec: T): Future[(
    DataSetAccessor,
    Traversable[Field],
    Source[JsObject, _],
    Boolean // save views and filters
  )]
}