package org.edena.store.elastic.omnisearch

import org.edena.core.store.Criterion._
import org.edena.core.store.ValueMapAux._
import org.edena.store.elastic.{ElasticBaseTest, FullTextOperator, FullTextSearchSettings, FullTextSearchType, KnnResult, KnnSearchSettings, SimpleQueryStringOperator, SimpleQueryStringQuery, SimpleQueryStringSettings}
import org.edena.store.elastic.knn.{Article, ArticleStoreModule, ArticleStoreTypes}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AsyncFlatSpec

import scala.concurrent.Await
import scala.concurrent.duration._

/**
 * `simple_query_string` full-text search: its operators in an omni search (alone and with kNN, counted, restricted by
 * a required criterion) and as the query of the highlights.
 */
class SimpleQueryStringSearchTest extends AsyncFlatSpec with BeforeAndAfterAll with ElasticBaseTest {

  override protected val modules = super.modules ++ Seq(new ArticleStoreModule("test_articles_simple_query_string"))

  private lazy val store = instance[ArticleStoreTypes.ArticleStore]

  // the query vector, near to 'Birds' (nature) and less so to 'Goldfish' (pets); the others are random (far)
  private val queryVector = Article.randomNormalizedVector(seed = 4004)

  private def article(title: String, content: String, category: String, embedding: Seq[Double]) =
    Article(title = title, content = content, category = category, rating = 4.0, embedding = embedding)

  private val articles = Seq(
    article("Dog walk", "The little person walked the dog in the park.", "pets", Article.randomNormalizedVector(seed = 11)),
    article("Cat chair", "A cat sleeps on a little chair next to a person.", "pets", Article.randomNormalizedVector(seed = 12)),
    article("Birds", "Birds sing in the morning.", "nature", Article.similarVector(queryVector, 0.95, seed = 13)),
    article("Dog and cat", "The dog and the cat play together.", "pets", Article.randomNormalizedVector(seed = 14)),
    article("Reading", "A person reads a little book.", "reading", Article.randomNormalizedVector(seed = 15)),
    article("Goldfish", "Goldfish swim slowly in a bowl.", "pets", Article.similarVector(queryVector, 0.85, seed = 16))
  )

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    // one by one: the suite's (serial) execution context doesn't run chained futures while this thread blocks
    Await.result(store.deleteAll, 30.seconds)
    Await.result(store.save(articles), 30.seconds)
    Await.result(store.refresh, 30.seconds)
  }

  override protected def afterAll(): Unit = {
    Await.result(store.deleteAll, 30.seconds)
    Await.result(store.deleteIndex, 30.seconds)
    super.afterAll()
  }

  // all the words of a group (with no operator between them) are required
  private val andSettings =
    FullTextSearchSettings(searchType = FullTextSearchType.SimpleQueryString, operator = Some(FullTextOperator.And))

  private val orSettings =
    FullTextSearchSettings(searchType = FullTextSearchType.SimpleQueryString, operator = Some(FullTextOperator.Or))

  private def titles(results: Traversable[KnnResult]) =
    results.flatMap(_.valueMap.getAs[String]("title")).toSet

  private def search(query: String, settings: FullTextSearchSettings = andSettings) =
    store.findAsValueMapOmni(
      fullTextFields = Seq("content"),
      fullTextQuery = Some(query),
      fullTextSettings = settings,
      projection = Seq("title")
    ).map(titles)

  "SimpleQueryStringSearchTest" should "OR the alternatives" in {
    search("dog | cat").map {
      _ shouldBe Set("Dog walk", "Cat chair", "Dog and cat")
    }
  }

  it should "require all the words of a group with the And operator, and any of them with Or" in {
    for {
      groups <- search("(dog cat) | birds")
      and <- search("dog cat")
      or <- search("dog cat", orSettings)
    } yield {
      groups shouldBe Set("Dog and cat", "Birds")
      and shouldBe Set("Dog and cat")
      or shouldBe Set("Dog walk", "Cat chair", "Dog and cat")
    }
  }

  it should "match a quoted phrase only as a phrase" in {
    for {
      phrase <- search("\"little person\"")
      words <- search("little person")
    } yield {
      phrase shouldBe Set("Dog walk")
      words shouldBe Set("Dog walk", "Cat chair", "Reading")
    }
  }

  it should "exclude a negated word" in {
    search("dog -cat").map {
      _ shouldBe Set("Dog walk")
    }
  }

  it should "match a prefix and a fuzzy word" in {
    for {
      prefix <- search("bird*")
      fuzzy <- search("cta~1")
    } yield {
      prefix shouldBe Set("Birds")
      fuzzy shouldBe Set("Cat chair", "Dog and cat")
    }
  }

  it should "read a left-out operator's characters as text" in {
    def without(operators: SimpleQueryStringOperator*) =
      andSettings.copy(simpleQueryString = SimpleQueryStringSettings(SimpleQueryStringOperator.values -- operators))

    for {
      noPrefix <- search("bird*", without(SimpleQueryStringOperator.Prefix))
      noFuzzy <- search("cta~1", without(SimpleQueryStringOperator.Fuzzy))
      // 'dog' and 'cat' (the default operator)
      noOr <- search("dog | cat", without(SimpleQueryStringOperator.Or))
      // the others still work
      orWithoutPrefix <- search("dog | cat", without(SimpleQueryStringOperator.Prefix, SimpleQueryStringOperator.Fuzzy))
      // no operators at all: 'dog' and 'walked', rather than 'dog' without 'walked'
      none <- search("dog -walked", andSettings.copy(simpleQueryString = SimpleQueryStringSettings(Set())))
      not <- search("dog -walked")
    } yield {
      noPrefix shouldBe empty
      noFuzzy shouldBe empty
      noOr shouldBe Set("Dog and cat")
      orWithoutPrefix shouldBe Set("Dog walk", "Cat chair", "Dog and cat")
      none shouldBe Set("Dog walk")
      not shouldBe Set("Dog and cat")
    }
  }

  it should "list the operators as the query's flags" in {
    SimpleQueryStringQuery("x").flags shouldBe "AND|OR|NOT|PHRASE|PREFIX|PRECEDENCE|ESCAPE|WHITESPACE|FUZZY|NEAR|SLOP"
    SimpleQueryStringQuery("x", operators = Set(SimpleQueryStringOperator.Phrase, SimpleQueryStringOperator.Or)).flags shouldBe "OR|PHRASE"
    SimpleQueryStringQuery("x", operators = Set()).flags shouldBe "NONE"
  }

  it should "match nothing for a value that doesn't fit a field's type, or fail if not lenient" in {
    def searchRating(lenient: Boolean) =
      store.findAsValueMapOmni(
        fullTextFields = Seq("rating"),
        fullTextQuery = Some("dog"),
        fullTextSettings = andSettings.copy(simpleQueryString = SimpleQueryStringSettings(lenient = lenient)),
        projection = Seq("title")
      )

    for {
      lenient <- searchRating(lenient = true)
      strict <- searchRating(lenient = false).failed
    } yield {
      lenient shouldBe empty
      strict shouldBe an[org.edena.core.store.EdenaDataStoreException]
    }
  }

  it should "refuse the fuzziness of the whole query, as a failed Future" in {
    val settings = andSettings.copy(fuzziness = Some("AUTO"))

    for {
      counted <- store
        .countOmni(fullTextFields = Seq("content"), fullTextQuery = Some("dog"), fullTextSettings = settings)
        .failed
      found <- store
        .findAsValueMapOmni(fullTextFields = Seq("content"), fullTextQuery = Some("dog"), fullTextSettings = settings)
        .failed
    } yield {
      counted shouldBe an[IllegalArgumentException]
      counted.getMessage should include("fuzziness")
      found shouldBe an[IllegalArgumentException]
    }
  }

  it should "add the kNN hits and count them, also with a required criterion" in {
    val knnSettings = KnnSearchSettings(k = 1, numCandidates = Some(10))

    def hybridSearch(requiredCriterion: org.edena.core.store.Criterion) =
      store.findAsValueMapOmni(
        fullTextFields = Seq("content"),
        fullTextQuery = Some("dog | cat"),
        fullTextSettings = andSettings,
        vectorField = Some("embedding"),
        knnQueryVector = Some(queryVector),
        knnSettings = knnSettings,
        projection = Seq("title"),
        limit = Some(100),
        requiredCriterion = requiredCriterion
      )

    def hybridCount(requiredCriterion: org.edena.core.store.Criterion) =
      store.countOmni(
        fullTextFields = Seq("content"),
        fullTextQuery = Some("dog | cat"),
        fullTextSettings = andSettings,
        vectorField = Some("embedding"),
        knnQueryVector = Some(queryVector),
        knnSettings = knnSettings,
        requiredCriterion = requiredCriterion
      )

    for {
      unrestricted <- hybridSearch(org.edena.core.store.NoCriterion)
      unrestrictedCount <- hybridCount(org.edena.core.store.NoCriterion)
      pets <- hybridSearch("category" #== "pets")
      petsCount <- hybridCount("category" #== "pets")
    } yield {
      // the word matches + the nearest doc ('Birds', found by its meaning only)
      titles(unrestricted) shouldBe Set("Dog walk", "Cat chair", "Dog and cat", "Birds")
      unrestrictedCount shouldBe unrestricted.size

      // the required criterion restricts the kNN part too: the nearest pets doc instead of 'Birds'
      titles(pets) shouldBe Set("Dog walk", "Cat chair", "Dog and cat", "Goldfish")
      petsCount shouldBe pets.size
    }
  }

  private def highlights(
    query: String,
    criterion: org.edena.core.store.Criterion = org.edena.core.store.NoCriterion
  ) =
    store.findWithHighlight(
      highlightField = "content",
      criterion = criterion,
      projection = Seq("title"),
      fullTextQuery = Some(query),
      fullTextSettings = andSettings
    ).map {
      _.map { case (valueMap, fragments) =>
        // the words of a phrase may be marked one by one
        valueMap.getAs[String]("title").get -> fragments.mkString(" ").replace("</em> <em>", " ")
      }.toMap
    }

  it should "highlight the terms of each alternative of the full-text query" in {
    highlights("cat | \"little person\"").map { titleHighlights =>
      titleHighlights.keySet shouldBe Set("Dog walk", "Cat chair", "Dog and cat")

      titleHighlights("Dog walk") should include("<em>little person</em>")
      titleHighlights("Cat chair") should include("<em>cat</em>")
      titleHighlights("Dog and cat") should include("<em>cat</em>")

      // neither words of the query that don't match as the query has them (not as a phrase), nor other words
      titleHighlights("Cat chair") should not include ("<em>little</em>")
      titleHighlights("Cat chair") should not include ("<em>person</em>")
      all(titleHighlights.values) should not include ("<em>dog</em>")
    }
  }

  it should "highlight only the docs matching both the criterion and the full-text query" in {
    highlights("dog | cat", "title" #-> Seq("Dog walk", "Birds")).map { titleHighlights =>
      // 'Birds' matches the criterion only
      titleHighlights.keySet shouldBe Set("Dog walk")
      titleHighlights("Dog walk") should include("<em>dog</em>")
    }
  }
}
