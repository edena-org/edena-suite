package org.edena.ada.web.controllers.dataset.datatrans

import org.edena.ada.server.models.datatrans.{GroupByAggregation, GroupByOrder, GroupByTransformation}
import org.edena.play.controllers.WebContext
import play.api.data.Forms._
import play.api.data.format.Formatter
import views.html.{datasettrans => view}
import org.edena.core.DefaultTypes.Seq

/**
  * The create / edit form of [[GroupByTransformation]]: the order and the aggregations are JSON arrays.
  */
object GroupByFormViews extends DataSetTransformationFormViews[GroupByTransformation] {

  private implicit val ordersFormatter: Formatter[Seq[GroupByOrder]] = prettyJsonFormatter[Seq[GroupByOrder]]
  private implicit val aggregationsFormatter: Formatter[Seq[GroupByAggregation]] = prettyJsonFormatter[Seq[GroupByAggregation]]

  override protected val extraMappings =
    Seq(
      // comma-separated
      "groupByFieldNames" -> of(seqFormatter).verifying("At least one field required.", _.nonEmpty),
      "orderBy" -> default(of[Seq[GroupByOrder]], Nil),
      "aggregations" -> of[Seq[GroupByAggregation]].verifying("At least one aggregation required.", _.nonEmpty)
    )

  override protected def viewElements(implicit webContext: WebContext) =
    idForm => view.groupByElements(idForm.id, idForm.form)
}
