package org.edena.store.elastic

/**
 * Elasticsearch optimistic-concurrency coordinates (`_seq_no` and `_primary_term`) of a
 * document, returned alongside the entity by `getWithVersion` and checked atomically on the
 * primary shard by `saveIfMatch` and `deleteIfMatch`.
 */
final case class ElasticDocVersion(
  seqNo: Long,
  primaryTerm: Long
)

/** A document together with its current Elasticsearch `_seq_no` and `_primary_term`. */
final case class ElasticVersionedDoc[+E](
  entity: E,
  version: ElasticDocVersion
)
