package org.edena.store.elastic

import org.edena.core.store.EdenaDataStoreException

/**
 * An index couldn't be created because it already exists (Elasticsearch's `resource_already_exists_exception`), e.g.
 * created meanwhile by another process.
 */
class ElasticIndexAlreadyExistsException(message: String) extends EdenaDataStoreException(message)
