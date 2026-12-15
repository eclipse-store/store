package org.eclipse.store.gigamap.lucene;

/*-
 * #%L
 * EclipseStore GigaMap Lucene
 * %%
 * Copyright (C) 2023 - 2026 MicroStream Software
 * %%
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 * 
 * SPDX-License-Identifier: EPL-2.0
 * #L%
 */

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.Field.Store;
import org.apache.lucene.document.LongField;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.flexible.core.QueryNodeException;
import org.apache.lucene.queryparser.flexible.standard.StandardQueryParser;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.*;
import org.apache.lucene.util.IOUtils;
import org.eclipse.serializer.collections.BulkList;
import org.eclipse.serializer.exceptions.IORuntimeException;
import org.eclipse.serializer.math.XMath;
import org.eclipse.serializer.persistence.binary.types.BinaryTypeHandler;
import org.eclipse.serializer.persistence.types.Storer;
import org.eclipse.serializer.util.X;
import org.eclipse.serializer.util.logging.Logging;
import org.eclipse.store.gigamap.types.*;

import java.io.Closeable;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

import org.slf4j.Logger;

import static org.eclipse.serializer.util.X.notNull;


/**
 * Represents a Lucene-based index for managing and querying entities of type E.
 * This interface extends both the {@link IndexGroup} interface and the {@link Closeable} interface,
 * providing methods for querying entities using Lucene queries and text search, as well as lifecycle
 * management methods for closing the index.
 *
 * @param <E> The type of entity managed by the index.
 */
public interface LuceneIndex<E> extends IndexGroup<E>, Closeable
{
	/**
	 * A functional interface for consuming search results retrieved from a Lucene index.
	 * <p>
	 * The {@code SearchResultAcceptor} interface provides a method for accepting individual
	 * search results from a query execution. It is used to process the ID, entity,
	 * and associated relevance score of each search result.
	 *
	 * @param <E> the type of the entity associated with the search result
	 */
	public interface SearchResultAcceptor<E>
	{
		public void accept(long entityId, E entity, float score);
	}
	
	/**
	 * Executes a query against the Lucene index and processes the results using the provided
	 * {@code SearchResultAcceptor}. This method allows defining custom logic for handling each
	 * search result, including its entity ID, associated entity, and relevance score.
	 *
	 * @param <A> the type of the {@code SearchResultAcceptor} that will process the search results
	 * @param query the {@code Query} object representing the search criteria to be executed
	 * @param searchResultAcceptor an instance of {@code SearchResultAcceptor} to handle each search result
	 *                             returned by the query execution
	 * @return the {@code SearchResultAcceptor} instance provided as a parameter, potentially modified
	 *         during the result handling process
	 */
	public <A extends SearchResultAcceptor<? super E>> A query(Query query, A searchResultAcceptor);
	
	/**
	 * Executes a query against the Lucene index and processes the results using the provided
	 * {@code SearchResultAcceptor}. This method allows defining custom logic for handling each
	 * search result, including its entity ID, associated entity, and relevance score, with a limit
	 * on the maximum number of results.
	 *
	 * @param <A> the type of the {@code SearchResultAcceptor} that will process the search results
	 * @param query the {@code Query} object representing the search criteria to be executed
	 * @param maxResults the maximum number of search results that should be processed;
	 *                   a non-positive value processes no results at all
	 * @param searchResultAcceptor an instance of {@code SearchResultAcceptor} to handle each search result
	 *                             returned by the query execution
	 * @return the {@code SearchResultAcceptor} instance provided as a parameter, potentially modified
	 *         during the result handling process
	 */
	public <A extends SearchResultAcceptor<? super E>> A query(Query query, int maxResults, A searchResultAcceptor);
	
	/**
	 * Executes a query against the Lucene index using the specified query text and processes the results
	 * using the provided {@code SearchResultAcceptor}. This method allows defining custom logic for
	 * handling each search result, including its entity ID, associated entity, and relevance score.
	 *
	 * @param <A> the type of the {@code SearchResultAcceptor} that will process the search results
	 * @param queryText the text representation of the query to be executed
	 * @param searchResultAcceptor an instance of {@code SearchResultAcceptor} to handle each search result
	 *                              returned by the query execution
	 * @return the {@code SearchResultAcceptor} instance provided as a parameter, potentially modified
	 *         during the result handling process
	 */
	public <A extends SearchResultAcceptor<? super E>> A query(String queryText, A searchResultAcceptor);
	
	/**
	 * Executes a query against the Lucene index using the specified query text and processes
	 * the results using the provided {@code SearchResultAcceptor}. This method allows defining
	 * custom logic for handling each search result, including its entity ID, associated entity,
	 * and relevance score, with a limit on the maximum number of results.
	 *
	 * @param <A> the type of the {@code SearchResultAcceptor} that will process the search results
	 * @param queryText the text representation of the query to be executed
	 * @param maxResults the maximum number of search results that should be processed;
	 *                   a non-positive value processes no results at all
	 * @param searchResultAcceptor an instance of {@code SearchResultAcceptor} to handle each search result
	 *                              returned by the query execution
	 * @return the {@code SearchResultAcceptor} instance provided as a parameter, potentially modified
	 *         during the result handling process
	 */
	public <A extends SearchResultAcceptor<? super E>> A query(String queryText, int maxResults, A searchResultAcceptor);
	
	/**
	 * Executes a query against the Lucene index and returns a list of entities
	 * that match the provided search criteria. Uses the current {@link GigaMap} size as the
	 * default result limit, so an empty {@link GigaMap} yields an empty list.
	 *
	 * @param query the {@code Query} object representing the search criteria to be executed
	 * @return a {@code List} of entities of type {@code E} that match the query
	 */
	public default List<E> query(final Query query)
	{
		final List<E> result = new ArrayList<>();
		this.query(query, (entityId, entity, score) -> result.add(entity));
		return result;
	}
	
	/**
	 * Executes a query against the Lucene index and returns a list of entities
	 * that match the provided search criteria, with a limit on the maximum number of results.
	 *
	 * @param query the {@code Query} object representing the search criteria to be executed
	 * @param maxResults the maximum number of search results to be returned;
	 *                   a non-positive value returns no results at all
	 * @return a {@code List} of entities of type {@code E} that match the query
	 */
	public default List<E> query(final Query query, final int maxResults)
	{
		final List<E> result = new ArrayList<>();
		this.query(query, maxResults, (entityId, entity, score) -> result.add(entity));
		return result;
	}
	
	/**
	 * Executes a query against the Lucene index using the specified query text
	 * and returns a list of entities that match the query. Uses the current {@link GigaMap} size
	 * as the default result limit, so an empty {@link GigaMap} yields an empty list.
	 *
	 * @param queryText the text representation of the query to be executed
	 * @return a list of entities of type {@code E} that match the query
	 */
	public default List<E> query(final String queryText)
	{
		final List<E> result = new ArrayList<>();
		this.query(queryText, (entityId, entity, score) -> result.add(entity));
		return result;
	}
	
	/**
	 * Executes a query against the Lucene index using the specified query text and returns
	 * a list of entities matching the query, with a limit on the maximum number of results.
	 *
	 * @param queryText the text representation of the query to be executed
	 * @param maxResults the maximum number of search results to be returned;
	 *                   a non-positive value returns no results at all
	 * @return a list of entities of type {@code E} that match the query
	 */
	public default List<E> query(final String queryText, final int maxResults)
	{
		final List<E> result = new ArrayList<>();
		this.query(queryText, maxResults, (entityId, entity, score) -> result.add(entity));
		return result;
	}

	/**
	 * Executes a query against the Lucene index and returns a {@link LuceneSearchResult}
	 * carrying the matching entity ids, entities and relevance scores.
	 * <p>
	 * The returned result is also a {@link GigaMap.SubQuery} and can therefore be combined
	 * with other {@link GigaQuery} conditions via {@link GigaQuery#and(GigaMap.SubQuery)}.
	 *
	 * @param query the {@link Query} representing the search criteria
	 * @param maxResults the maximum number of search results to be returned;
	 *                   a non-positive value returns no results at all
	 * @return a {@link LuceneSearchResult} with the matching entries
	 */
	public LuceneSearchResult<E> search(Query query, int maxResults);

	/**
	 * Executes a query against the Lucene index and returns a {@link LuceneSearchResult}
	 * carrying the matching entity ids, entities and relevance scores.
	 * <p>
	 * The returned result is also a {@link GigaMap.SubQuery} and can therefore be combined
	 * with other {@link GigaQuery} conditions via {@link GigaQuery#and(GigaMap.SubQuery)}.
	 *
	 * @param queryText the text representation of the query to be executed
	 * @param maxResults the maximum number of search results to be returned;
	 *                   a non-positive value returns no results at all
	 * @return a {@link LuceneSearchResult} with the matching entries
	 */
	public LuceneSearchResult<E> search(String queryText, int maxResults);

	/**
	 * Executes a query against the Lucene index and returns a {@link LuceneSearchResult}
	 * carrying the matching entity ids, entities and relevance scores. Uses the current
	 * {@link GigaMap} size as the default result limit.
	 *
	 * @param query the {@link Query} representing the search criteria
	 * @return a {@link LuceneSearchResult} with the matching entries
	 */
	public LuceneSearchResult<E> search(Query query);

	/**
	 * Executes a query against the Lucene index using the specified query text and returns
	 * a {@link LuceneSearchResult} carrying the matching entity ids, entities and relevance
	 * scores. Uses the current {@link GigaMap} size as the default result limit.
	 *
	 * @param queryText the text representation of the query to be executed
	 * @return a {@link LuceneSearchResult} with the matching entries
	 */
	public LuceneSearchResult<E> search(String queryText);

    /**
     * Commits any pending changes to the Lucene index, ensuring that all modifications
     * are written and made visible to subsequent search operations. This operation
     * finalizes recent additions, updates, or deletions of indexed entities.
     * <p>
     * Note: If {@link LuceneContext#autoCommit()} returns {@code true}, which is the default,
     * this method doesn't need to be invoked explicitly. When {@code autoCommit()} is
     * {@code false}, pending changes are also committed automatically at each
     * {@code GigaMap.store()} boundary, so an explicit call is only needed to commit between
     * stores.
     * <p>
     * After a {@link GigaMap#reindex()} that failed while rebuilding, this rebuilds the index from the
     * entities first, and fails if that rebuild fails. A {@code reindex()} that could not open the
     * index changed nothing, so there is nothing to rebuild or commit.
     * <p>
     * For an index in an external directory, a commit that is not followed by a store of the {@link GigaMap}
     * may hold changes the storage does not have; such an index is rebuilt from the entities after a restart.
     *
     * @throws IllegalStateException if this index was removed from its map or shut down with its storage
     */
    public void commit();

	/**
	 * Closes this index and all resources associated with it, after committing its changes.
	 * <p>
	 * Note that this index can be re-used after it was closed.
	 * Internally, it uses lazy initialization, which will be triggered again after it was closed.
	 * <p>
	 * Removing the index from its {@link GigaMap} or shutting down the storage is final: the instance cannot
	 * be used any more, its searches and {@link #commit()} fail. After a restart, get the index from the loaded
	 * map again.
	 */
	@Override
	public void close();

	/**
	 * Changes where this index keeps its files, <b>effective from the next time it is loaded</b>. Files
	 * already open in this run stay where they are; no files are moved or deleted.
	 * <p>
	 * Only an index using {@link DirectoryCreator#MMap(java.nio.file.Path)} or
	 * {@link DirectoryCreator#MMap(IndexLocation)} has a location. The change reaches the storage with the
	 * next store of the parent {@link GigaMap}; a restart before that keeps the old location. Migration to
	 * a {@link IndexLocation#Named(String) named location} without re-indexing: change to
	 * {@code Named("x")}, store, and bind {@code "x"} to the current directory for the next start.
	 * <p>
	 * If the new location holds no index files (e.g. a new, empty directory), the index is rebuilt from
	 * the map's entities when it first opens its files after the next load, and a warning is logged. The
	 * full-text index is derived data, so nothing is lost, but a rebuild of a large map takes time: copy
	 * the files along to avoid it. The first open may be a query; the rebuild then runs inside it and holds
	 * the map's lock, so other operations on the map wait until it is done.
	 * <p>
	 * A change to a named location does not keep the old path in the storage: a library version without
	 * named locations can still read the storage, but every change to the map and every full-text query
	 * fails there, because each one opens this index. That is loud, instead of searching the outdated files
	 * at the old path.
	 *
	 * @param location the new location
	 * @throws IllegalStateException         if the index keeps no files in a directory, or the parent
	 *                                       {@link GigaMap} is not mutable
	 * @throws UnsupportedOperationException if the index uses its own {@link LuceneContext} implementation,
	 *                                       including a subclass of {@link LuceneContext.Default}, which
	 *                                       cannot be copied
	 */
	public void changeIndexLocation(IndexLocation location);


	public interface Internal<E> extends LuceneIndex<E>, IndexGroup.Internal<E>
	{
		// typing interface
	}
	
	
	public class Default<E> extends AbstractStateChangeFlagged implements Internal<E>
	{
		static BinaryTypeHandler<LuceneIndex.Default<?>> provideTypeHandler()
		{
			return BinaryHandlerLuceneIndexDefault.New();
		}


		private final static Logger LOG = Logging.getLogger(LuceneIndex.class);

		private final static String ENTITY_ID_FIELD = "_id_";

		// Commit user data of an external directory: "true" while the commit may hold changes the storage does
		// not have, "false" once a storage commit holds exactly its documents. Missing (older versions): "false".
		final static String UNSTORED_KEY = "eclipsestore.unstored";

		private final static Map<String, String> UNSTORED = Map.of(UNSTORED_KEY, "true");
		private final static Map<String, String> STORED   = Map.of(UNSTORED_KEY, "false");

		private static Query queryFor(final long entityId)
		{
			return LongField.newExactQuery(ENTITY_ID_FIELD, entityId);
		}
		
		///////////////////////////////////////////////////////////////////////////
		// instance fields //
		////////////////////
		
		final GigaMap<E>          gigaMap;
		// Not final: changeIndexLocation replaces it with a copy, effective from the next load.
		volatile LuceneContext<E> context;

		/**
		 * Optional registry for storage directory files, if the index data should be persisted directly inside the graph.
		 * Used by {@link GraphDirectory}, which will be created automatically, if no {@link DirectoryCreator} is provided,
		 * by the {@link LuceneContext}.
		 */
		ConcurrentHashMap<String, FileEntry> fileEntries;

		private transient Analyzer      analyzer;
		private transient Directory     directory;
		private transient IndexWriter   writer;
		private transient IndexSearcher searcher;

		/**
		 * The near-real-time reader, opened from {@link #writer} and (re)opened exclusively by
		 * {@link #refreshReaderIfNeeded()}.
		 * <p>
		 * Package-private rather than private so that {@code LuceneWritePathReaderTest} can assert that the
		 * write path never (re)opens it, matching the visibility already used for {@link #gigaMap},
		 * {@link #context} and {@link #fileEntries}.
		 */
		transient DirectoryReader reader;

		/**
		 * {@code true} when {@link #writer} mutations happened that {@link #reader} does not reflect yet.
		 * Write operations only set this flag instead of reopening the near-real-time reader; the reopen is
		 * deferred to the next search (see {@link #refreshReaderIfNeeded()}).
		 * <p>
		 * Deliberately not {@code volatile}: like all other transient Lucene state of this class it is
		 * exclusively read and written inside {@code synchronized(this.gigaMap)}.
		 */
		private transient boolean readerStale;

		// Directory of an MMap creator's location, resolved once per instance when it is registered or
		// loaded. Every later open, including one after close(), uses it, so neither a rebinding nor
		// changeIndexLocation moves the files in this run. Kept here rather than on the creator, which
		// several maps may share.
		private transient volatile Path resolvedDirectory;

		// Set after a load from storage and after close() until the next open, which rebuilds the index
		// from the entities if its directory holds no index files (see ensureWriter).
		private transient boolean checkFilesOnOpen;

		// Set when a rebuild from the entities failed, until a rebuild succeeds: the next open rebuilds the
		// index whatever its directory holds. The files then hold the last commit, which is what the rebuild
		// was meant to replace, and with manual commits may even lack changes that were never committed.
		// Also set when the instance is reloaded in the same run: an open writer (reloadedWhileOpen) or the files
		// may hold changes the reloaded map does not have, so the next use discards the writer and rebuilds.
		private transient boolean rebuildOnOpen;
		private transient boolean reloadedWhileOpen;

		// Terminal until the instance is loaded again: removed from its map, or its storage shut down. Writes
		// are then ignored, reads and commits fail. Volatile for the checks of searches that need no monitor.
		private transient volatile boolean removed ;
		private transient volatile boolean shutDown;

		// Set when the index is registered, until its first open: a directory that already holds an index with
		// documents is rejected instead of appended to.
		private transient boolean rejectExistingIndex;

		// Set after a load until the first open, which rebuilds the index if its last commit is marked unstored.
		private transient boolean checkUnstoredOnOpen;

		// Changes of the writer's documents, and how many of them the last commit holds. Never reset: a writer
		// that was discarded or rolled back is only replaced through a rebuild, which counts as changes.
		private transient long writeCounter   ;
		private transient long committedWrites;

		// Whether this instance committed changes to an external directory that a storage commit has not
		// confirmed yet, see onStorageCommit.
		private transient boolean committedUnstored;

		// The most changes a store saw whose storage commit succeeded; a reload counts as such a store. A store
		// that saw fewer and commits later overwrites the storage with an older state (staleStore). Nothing tells
		// when the storage has caught up, so the files stay marked unstored until a restart, also if this instance
		// is reloaded.
		private transient long    storedWrites;
		private transient boolean staleStore  ;

		// Whether an update or removal failed in this index although the map may have kept it. The files then do
		// not match the entities, and stay marked unstored until the index was rebuilt from them. A failed add
		// needs this only for an Error: the map rolls it back after an exception.
		private transient boolean missedWrite;

		///////////////////////////////////////////////////////////////////////////
		// constructors //
		/////////////////

		protected Default(
			final GigaMap<E>       gigaMap,
			final LuceneContext<E> context
		)
		{
			this(gigaMap, context, true);
		}

		protected Default(
			final GigaMap<E>       gigaMap,
			final LuceneContext<E> context,
			final boolean          stateChanged
		)
		{
			super(stateChanged);
			this.gigaMap = gigaMap;
			this.context = context;
		}
		
		
		
		///////////////////////////////////////////////////////////////////////////
		// methods //
		////////////
		
		@Override
		public GigaMap<E> parentMap()
		{
			return this.gigaMap;
		}

		@Override
		public void internalAdd(final long entityId, final E entity)
		{
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					if(this.ensureWriter())
					{
						// the rebuild from the map already indexed this entity (it is in the map by now)
						return;
					}

					this.writer.addDocument(this.toDocument(entityId, entity));
					this.noteWrite();
                    this.optCommit();
				}
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
			catch(final Error e)
			{
				this.missedWrite = true;
				throw e;
			}
		}
		
		@Override
		public void internalAddAll(final long firstEntityId, final Iterable<? extends E> entities)
		{
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					if(this.ensureWriter())
					{
						// the rebuild from the map already indexed these entities (they are in the map by now)
						return;
					}

					final List<Document> documents = new ArrayList<>();
					try
					{
						long currentEntityId = firstEntityId;
						for(final E entity : entities)
						{
							documents.add(this.toDocument(currentEntityId++, entity));
						}
					}
					catch(final Throwable t)
					{
						// the documents built so far are never indexed, so nothing else would close them
						for(final Document document : documents)
						{
							closeUnindexed(document, t);
						}
						throw t;
					}

					this.writer.addDocuments(documents);
					this.noteWrite();
                    this.optCommit();
				}
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
			catch(final Error e)
			{
				this.missedWrite = true;
				throw e;
			}
		}
		
		@Override
		public void internalRemove(final long entityId, final E entity)
		{
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					this.ensureWriter();

					this.writer.deleteDocuments(queryFor(entityId));
					this.noteWrite();
                    this.optCommit();
				}
			}
			catch(final IOException e)
			{
				this.missedWrite = true;
				throw new IORuntimeException(e);
			}
			catch(final RuntimeException | Error e)
			{
				this.missedWrite = true;
				throw e;
			}
		}
		
		@Override
		public void internalRemoveAll()
		{
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					this.ensureWriter();

					this.writer.deleteAll();
					this.noteWrite();
                    this.optCommit();
				}
			}
			catch(final IOException e)
			{
				this.missedWrite = true;
				throw new IORuntimeException(e);
			}
			catch(final RuntimeException | Error e)
			{
				this.missedWrite = true;
				throw e;
			}
		}

		@Override
		public void internalOnRegistered()
		{
			this.resolveLocation();
			// A new index must not append to an index another one left in its directory: its documents would
			// answer for the entity ids of this map.
			this.rejectExistingIndex = true;
			// the GigaMap may already hold entities at the moment this index is registered; index them
			// now so a full-text search sees pre-existing entities, not only those added afterwards.
			this.internalRebuild(false);
		}

		@Override
		public void internalReindex(final GigaMap<E> parentMap)
		{
			// Rebuild the whole index from the current entity state to recover from a stale index (e.g. an
			// entity mutated directly instead of via update()/apply()). The existing documents are dropped
			// first; otherwise this is the same batched back-fill as registration.
			this.internalRebuild(true);
		}

		private void internalRebuild(final boolean clearFirst)
		{
			// Documents are added incrementally (no per-entity commit, no buffering of the whole corpus)
			// and committed once at the end via optCommit, which honors the manual-commit contract: with
			// context.autoCommit() == false the back-fill performs no commit, leaving durability to the
			// user's explicit commit() (the near-real-time reader makes the documents queryable at the
			// next search, just like internalAdd).
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					if(clearFirst)
					{
						// Before anything is dropped: a populator that throws for one entity leaves the index as
						// it was, instead of a discarded writer that every later access rebuilds and fails on.
						this.gigaMap.iterateIndexed((entityId, entity) ->
							closeUnindexed(this.toDocument(entityId, entity))
						);
					}

					// this rebuilds from the map anyway, so no rebuild on open is needed, but only once it
					// has succeeded: a failure below must leave the index checked or rebuilt on the next open
					final boolean checkFiles    = this.checkFilesOnOpen;
					final boolean checkUnstored = this.checkUnstoredOnOpen;
					final boolean rebuild       = this.rebuildOnOpen;
					this.checkFilesOnOpen    = false;
					this.checkUnstoredOnOpen = !clearFirst && checkUnstored;
					this.rebuildOnOpen       = false;
					try
					{
						this.ensureWriter();

						if(clearFirst)
						{
							this.writer.deleteAll();
							this.noteWrite();
						}

						this.gigaMap.iterateIndexed(this::backfillDocument);

						// On a rebuild also commit when the map is empty, so the deleteAll itself is flushed.
						if(clearFirst || !this.gigaMap.isEmpty())
						{
							this.optCommit();
						}
						this.missedWrite = false;
					}
					catch(final Throwable t)
					{
						this.checkFilesOnOpen = checkFiles;
						if(this.writer == null)
						{
							this.checkUnstoredOnOpen = checkUnstored;
							// The writer did not open, or opening it rebuilt the index and that rebuild failed:
							// keep a rebuild mark the open set, or the old files would be served.
							this.rebuildOnOpen = rebuild || this.rebuildOnOpen;
						}
						else
						{
							// a partial rebuild must not stay in use, and neither may the last commit
							this.discardWriter(t);
							this.rebuildOnOpen = true;
						}
						throw t;
					}
				}
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
		}

		private void backfillDocument(final long entityId, final E entity)
		{
			// uses the GigaMap-assigned entityId (not a contiguous counter) so ENTITY_ID_FIELD stays the
			// authoritative id that queryFor(entityId) relies on for later update/remove.
			try
			{
				this.writer.addDocument(this.toDocument(entityId, entity));
				this.noteWrite();
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
		}

		/**
		 * Closes the reader and token stream of a field that is discarded without being indexed: the
		 * {@link IndexWriter} closes them once it has indexed a document, so a populator may open them, e.g. on a
		 * file. A token stream is reset before it is closed, as indexing does: a tokenizer takes over the reader set
		 * on it only when it is reset, and closes only a reader it took over. A token stream the populator reset
		 * itself would therefore lose its reader by that second reset.
		 * <p>
		 * A failure to close is ignored, since the field is not used anyway. Only a {@link VirtualMachineError}, which
		 * {@link IOUtils#closeWhileHandlingException(java.io.Closeable...)} rethrows after closing both, or a failing
		 * {@code readerValue()} or {@code tokenStreamValue()} of the field, gets through.
		 */
		private static void closeReaders(final IndexableField field)
		{
			final Reader      reader = field.readerValue();
			final TokenStream stream = field instanceof final Field f ? f.tokenStreamValue() : null;
			IOUtils.closeWhileHandlingException(
				reader,
				stream == null ? null : () ->
				{
					try
					{
						stream.reset();
					}
					finally
					{
						stream.close();
					}
				}
			);
		}

		/**
		 * {@link #closeReaders(IndexableField) Closes the readers} of every field of a document that is discarded
		 * without being indexed. What gets through stops the closing; the later fields stay open.
		 */
		private static void closeUnindexed(final Document document)
		{
			for(final IndexableField field : document)
			{
				closeReaders(field);
			}
		}

		/**
		 * {@link #closeReaders(IndexableField) Closes the readers} of every field of a document that is discarded
		 * because of {@code failure}. What gets through is added to that failure as suppressed instead of replacing
		 * it, except a {@link VirtualMachineError}: as with {@link IOUtils}, it wins, carries the failure as
		 * suppressed, and stops the closing, also of any further document.
		 */
		private static void closeUnindexed(final Document document, final Throwable failure)
		{
			for(final IndexableField field : document)
			{
				try
				{
					closeReaders(field);
				}
				catch(final Throwable t)
				{
					// the VM may throw one shared OutOfMemoryError, which cannot suppress itself
					if(t instanceof VirtualMachineError)
					{
						if(t != failure)
						{
							t.addSuppressed(failure);
						}
						throw t;
					}
					if(t != failure)
					{
						failure.addSuppressed(t);
					}
				}
			}
		}

		private Document toDocument(final long entityId, final E entity)
		{
			final Document document = new Document();
			document.add(new LongField(ENTITY_ID_FIELD, entityId, Store.YES));
			try
			{
				this.context.documentPopulator().populate(document, entity);
			}
			catch(final Throwable t)
			{
				// what the populator added before it failed is never indexed, so nothing else would close it
				closeUnindexed(document, t);
				throw t;
			}
			return document;
		}

		@Override
		public void internalPrepareIndicesUpdate(final E replacedEntity)
		{
			// no-op
		}
		
		@Override
		public void internalFinishIndicesUpdate()
		{
			// no-op
		}
		
		@Override
		public void internalUpdateIndices(
			final long                         entityId         ,
			final E                            replacedEntity   ,
			final E                            entity           ,
			final CustomConstraints<? super E> customConstraints
		)
		{
			try
			{
				synchronized(this.gigaMap)
				{
					if(this.isDetached())
					{
						// removed or shut down: the map goes on without this index, see internalDispose
						return;
					}

					this.ensureWriter();

					this.writer.updateDocuments(queryFor(entityId), List.of(this.toDocument(entityId, entity)));
					this.noteWrite();
                    this.optCommit();
				}
			}
			catch(final IOException e)
			{
				this.missedWrite = true;
				throw new IORuntimeException(e);
			}
			catch(final RuntimeException | Error e)
			{
				this.missedWrite = true;
				throw e;
			}
		}
		
		@Override
		public <A extends SearchResultAcceptor<? super E>> A query(final String queryText, final A searchResultAcceptor)
		{
			return this.query(queryText, this.defaultMaxResults(), searchResultAcceptor);
		}
		
		@Override
		public <A extends SearchResultAcceptor<? super E>> A query(
			final String queryText           ,
			final int    maxResults          ,
			final A      searchResultAcceptor
		)
		{
			this.ensureUsable();
			if(maxResults <= 0)
			{
				return searchResultAcceptor;
			}
			
			try
			{
				this.searchHits(queryText, null, maxResults, searchResultAcceptor);
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}

			return searchResultAcceptor;
		}
		
		@Override
		public <A extends SearchResultAcceptor<? super E>> A query(final Query query, final A searchResultAcceptor)
		{
			return this.query(query, this.defaultMaxResults(), searchResultAcceptor);
		}
		
		@Override
		public <A extends SearchResultAcceptor<? super E>> A query(
			final Query query               ,
			final int   maxResults          ,
			final A     searchResultAcceptor
		)
		{
			// Lucene's IndexSearcher.search(query, numHits) rejects numHits <= 0. A non-positive limit
			// simply means "no results wanted", which most notably happens for the default-maxResults
			// overloads on an empty map (defaultMaxResults() derives from gigaMap.size()), so return the
			// unmodified acceptor instead of throwing - just like the sibling overloads do.
			this.ensureUsable();
			if(maxResults <= 0)
			{
				return searchResultAcceptor;
			}

			try
			{
				this.searchHits(null, query, maxResults, searchResultAcceptor);
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}

			return searchResultAcceptor;
		}

		/*
		 * Passes the hits to the acceptor, best first, each with its entity. Must be called while holding the
		 * this.gigaMap monitor, as a whole: no write comes between two hits, and the acceptor may rely on the
		 * monitor.
		 */
		private void acceptHits(final Hits hits, final SearchResultAcceptor<? super E> searchResultAcceptor)
		{
			for(int i = 0; i < hits.entityIds.length; i++)
			{
				final long entityId = hits.entityIds[i];
				final E    entity;
				if((entity = this.gigaMap.get(entityId)) != null)
				{
					searchResultAcceptor.accept(entityId, entity, hits.scoreDocs[i].score);
				}
			}
		}

		@Override
		public LuceneSearchResult<E> search(final Query query)
		{
			return this.search(notNull(query), this.defaultMaxResults());
		}

		@Override
		public LuceneSearchResult<E> search(final String queryText)
		{
			return this.search(notNull(queryText), this.defaultMaxResults());
		}

		@Override
		public LuceneSearchResult<E> search(final Query query, final int maxResults)
		{
			notNull(query);
			this.ensureUsable();
			if(maxResults <= 0)
			{
				return new LuceneSearchResult.Default<>(X.empty());
			}
			try
			{
				return this.toSearchResult(this.searchHits(null, query, maxResults, null));
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
		}

		@Override
		public LuceneSearchResult<E> search(final String queryText, final int maxResults)
		{
			notNull(queryText);
			this.ensureUsable();
			if(maxResults <= 0)
			{
				return new LuceneSearchResult.Default<>(X.empty());
			}
			try
			{
				return this.toSearchResult(this.searchHits(queryText, null, maxResults, null));
			}
			catch(final IOException e)
			{
				throw new IORuntimeException(e);
			}
		}

		// the hits as a result whose entries load their entities from the map when they are asked for them.
		private LuceneSearchResult<E> toSearchResult(final Hits hits)
		{
			final BulkList<ScoredSearchResult.Entry<E>> entries = BulkList.New(hits.entityIds.length);
			for(int i = 0; i < hits.entityIds.length; i++)
			{
				entries.add(new ScoredSearchResult.Entry.Default<>(
					hits.entityIds[i]        ,
					hits.scoreDocs[i].score  ,
					this.gigaMap
				));
			}
			return new LuceneSearchResult.Default<>(entries);
		}

		/*
		 * The hits of a search, best first, and the entity id of each, with the reader and the query they were
		 * found with.
		 */
		private static final class Hits
		{
			final IndexReader reader   ;
			final Query       query    ;
			final ScoreDoc[]  scoreDocs;
			final long[]      entityIds;

			Hits(
				final IndexReader reader   ,
				final Query       query    ,
				final ScoreDoc[]  scoreDocs,
				final long[]      entityIds
			)
			{
				super();
				this.reader    = reader   ;
				this.query     = query    ;
				this.scoreDocs = scoreDocs;
				this.entityIds = entityIds;
			}
		}

		/*
		 * The hits for the index as it is now: the passed ones if the index is still on the reader they were found
		 * with and neither a write nor a reload of the index came since. Otherwise an id may now stand for an
		 * entity that does not match the query (changed by set() or update(), or a new one after removeAll()), so
		 * the search runs again.
		 * Must be called while holding the this.gigaMap monitor.
		 */
		private Hits currentHits(final Hits hits, final int maxResults) throws IOException
		{
			if(this.reader == hits.reader && !this.readerStale && !this.reloadedWhileOpen)
			{
				return hits;
			}
			this.refreshReaderIfNeeded();
			return collectHits(this.searcher, hits.query, maxResults);
		}

		private static Hits collectHits(final IndexSearcher searcher, final Query query, final int maxResults)
		throws IOException
		{
			final TopDocs topDocs = searcher.search(query, maxResults);
			return new Hits(
				searcher.getIndexReader()                ,
				query                                    ,
				topDocs.scoreDocs                        ,
				entityIds(searcher, topDocs.scoreDocs)
			);
		}

		/*
		 * Searches the index for the query, given as a text to parse or as a query, reads the entity ids of the
		 * hits and, if an acceptor is passed, passes the hits to it.
		 *
		 * Only the preparation holds the map's monitor: refreshing the reader, taking a reference to it and
		 * parsing the text, which uses the analyzer that close() closes. The search and the read of the ids run
		 * outside it, so that the map's other callers, e.g. size() and get(), and other searches do not wait for
		 * them. They read the index as it was when the reference was taken: a write, a refresh or a close of the
		 * index meanwhile gives up only the index's own reference to the reader, which stays readable until this
		 * search releases its own.
		 *
		 * The returned hits hold for the index as it is when the search returns, as if it had run under the
		 * monitor as a whole: after a write meanwhile, the search runs again under the monitor, see currentHits.
		 * The acceptor gets them in the same monitor section, so no write comes in between.
		 *
		 * On a thread that already holds the monitor, the whole search runs under it.
		 */
		private Hits searchHits(
			final String                          queryText           ,
			final Query                           query               ,
			final int                             maxResults          ,
			final SearchResultAcceptor<? super E> searchResultAcceptor
		)
		throws IOException
		{
			final Query         parsed  ;
			final IndexSearcher searcher;
			synchronized(this.gigaMap)
			{
				this.ensureUsable();
				this.refreshReaderIfNeeded();
				parsed   = queryText != null ? this.parse(queryText) : query;
				searcher = this.searcher;
				// the search's own reference, on top of the index's
				searcher.getIndexReader().incRef();
			}
			final Hits hits;
			try
			{
				hits = collectHits(searcher, parsed, maxResults);
			}
			catch(final Throwable t)
			{
				this.release(searcher, t);
				throw t;
			}
			synchronized(this.gigaMap)
			{
				this.release(searcher, null);
				// the index may have been removed or shut down while the search ran without the monitor
				this.ensureUsable();
				final Hits current = this.currentHits(hits, maxResults);
				if(searchResultAcceptor != null)
				{
					this.acceptHits(current, searchResultAcceptor);
				}
				return current;
			}
		}

		/*
		 * Gives up the search's own reference to its reader. If the index gave up the reader meanwhile, this
		 * closes it, which lets the writer delete the files only that reader still used. Under the map's monitor,
		 * like the index's writes: a graph directory keeps the files in fileEntries, which GigaMap.store()
		 * serializes. A failure is added to that of the search, if the search failed.
		 */
		private void release(final IndexSearcher searcher, final Throwable searchFailure) throws IOException
		{
			synchronized(this.gigaMap)
			{
				try
				{
					searcher.getIndexReader().decRef();
				}
				catch(final IOException | RuntimeException e)
				{
					if(searchFailure == null)
					{
						throw e;
					}
					searchFailure.addSuppressed(e);
				}
			}
		}

		// Must be called while holding the this.gigaMap monitor: uses the analyzer, which close() closes.
		private Query parse(final String queryText)
		{
			final StandardQueryParser queryParser = new StandardQueryParser(this.analyzer);
			queryParser.setAllowLeadingWildcard(true);
			try
			{
				return queryParser.parse(queryText, ENTITY_ID_FIELD);
			}
			catch(final QueryNodeException e)
			{
				throw new RuntimeException(e);
			}
		}

		/**
		 * The entity ids of the passed hits, in the order of the hits.
		 * <p>
		 * The ids are read from the doc values that {@link LongField} writes for {@link #ENTITY_ID_FIELD} next to
		 * the stored field: one lookup per hit. Reading the stored field instead decompresses the whole block of
		 * documents the hit lies in, for every hit, which made up most of the cost of a search with many hits.
		 * <p>
		 * Doc values are only read forward within a segment, so the hits are visited in document order and the
		 * ids put back at the positions of their hits. A segment without doc values for the field is read from
		 * its stored fields as before, and so is a document with more than one value for it: a populator may add
		 * its own field of that name, and the doc values return the smallest value first, the stored fields the
		 * first one added, which is the entity id.
		 */
		static long[] entityIds(final IndexSearcher searcher, final ScoreDoc[] scoreDocs) throws IOException
		{
			final long[] entityIds = new long[scoreDocs.length];
			if(scoreDocs.length == 0)
			{
				return entityIds;
			}

			// document number in the upper half, position of the hit in the lower: sorts by document without boxing.
			final long[] byDocument = new long[scoreDocs.length];
			for(int i = 0; i < scoreDocs.length; i++)
			{
				byDocument[i] = (long)scoreDocs[i].doc << Integer.SIZE | i;
			}
			Arrays.sort(byDocument);

			final List<LeafReaderContext> leaves       = searcher.getIndexReader().leaves();
			LeafReaderContext             leaf         = null;
			SortedNumericDocValues        idValues     = null;
			int                           leafEnd      = 0;
			StoredFields                  storedFields = null;
			Set<String>                   idOnly       = null;
			for(final long entry : byDocument)
			{
				final int document = (int)(entry >>> Integer.SIZE);
				final int position = (int)entry;
				if(leaf == null || document >= leafEnd)
				{
					leaf     = leaves.get(ReaderUtil.subIndex(document, leaves));
					leafEnd  = leaf.docBase + leaf.reader().maxDoc();
					idValues = leaf.reader().getSortedNumericDocValues(ENTITY_ID_FIELD);
				}
				if(idValues != null && idValues.advanceExact(document - leaf.docBase) && idValues.docValueCount() == 1)
				{
					entityIds[position] = idValues.nextValue();
					continue;
				}
				if(storedFields == null)
				{
					storedFields = searcher.storedFields();
					idOnly       = Set.of(ENTITY_ID_FIELD);
				}
				entityIds[position] = storedFields
					.document(document, idOnly)
					.getField(ENTITY_ID_FIELD).numericValue().longValue()
				;
			}

			return entityIds;
		}
		
		@Override
		public void clearStateChangeMarkers()
		{
			// no-op
		}

        @Override
        public void commit()
        {
            synchronized(this.gigaMap)
            {
                this.ensureUsable();
                try
                {
                    // after a failed rebuild or a fatal error there is nothing valid to commit: rebuild first, or fail
                    if(this.rebuildOnOpen || this.writer != null)
                    {
                        this.ensureWriter();
                    }
                    if(this.writer != null)
                    {
                        this.commitChanges();
                    }
                }
                catch(final IOException e)
                {
                    throw new IORuntimeException(e);
                }
            }
        }

		@Override
		protected final void storeChildren(final Storer storer)
		{
			// this is just a local, partial lock that does NOT protect the whole giga map storing process. See GigaMap#store.
			synchronized(this.parentMap())
			{
				super.storeChildren(storer);
			}
		}

		@Override
		protected void storeChangedChildren(final Storer storer)
		{
			if(this.fileEntries != null)
			{
				storer.store(this.fileEntries);
				storer.storeAll(this.fileEntries.values());
			}
		}

		@Override
		protected void clearChildrenStateChangeMarkers()
		{
			// no-op
		}

		@Override
		public void close()
		{
			synchronized(this.gigaMap)
			{
				final IndexWriter     writer    = this.writer   ;
				final DirectoryReader reader    = this.reader   ;
				final Analyzer        analyzer  = this.analyzer ;
				final Directory       directory = this.directory;

				// Committed through the common path, so that the commit carries the unstored mark. The writer's
				// own commit on close then has nothing left to commit.
				Throwable failure = null;
				if(writer != null)
				{
					try
					{
						this.commitChanges();
					}
					catch(final Throwable t)
					{
						failure = t;
					}
				}

				this.analyzer    = null;
				this.directory   = null;
				this.writer      = null;
				this.reader      = null;
				this.searcher    = null;
				this.readerStale = false;

				// A ByteBuffers directory is gone with the close, so the next open must rebuild it. Files
				// that survive, like MMap ones the writer committed on close, are reused.
				this.checkFilesOnOpen = true;

				if(writer != null)
				{
					// After a failed commit, closing would only retry it: roll back instead.
					final Throwable writerFailure = failure != null
						? closeInto(writer::rollback, failure)
						: closeInto(writer, null)
					;
					if(writerFailure != null)
					{
						// the uncommitted changes are gone, so the files lack them: rebuild on the next open
						this.rebuildOnOpen = true;
						failure = writerFailure;
					}
				}
				failure = closeInto(reader   , failure);
				failure = closeInto(analyzer , failure);
				failure = closeInto(directory, failure);
				if(failure != null)
				{
					throw asUnchecked(failure);
				}
			}
		}

		/**
		 * Closes the passed resource, if any. Its failure becomes the result if there was none yet, otherwise
		 * it is added to the existing one as suppressed.
		 */
		private static Throwable closeInto(final Closeable closeable, final Throwable failure)
		{
			if(closeable == null)
			{
				return failure;
			}
			try
			{
				closeable.close();
			}
			catch(final Throwable t)
			{
				if(failure == null)
				{
					return t;
				}
				if(t != failure)
				{
					failure.addSuppressed(t);
				}
			}
			return failure;
		}

		private static RuntimeException asUnchecked(final Throwable failure)
		{
			if(failure instanceof RuntimeException)
			{
				return (RuntimeException)failure;
			}
			if(failure instanceof Error)
			{
				throw (Error)failure;
			}
			if(failure instanceof IOException)
			{
				return new IORuntimeException((IOException)failure);
			}
			return new RuntimeException(failure);
		}

		/**
		 * Called by {@link GigaIndices} when this index leaves its map. A removed index is closed (its changes
		 * committed as by {@link #close()}) and stays unusable; a failing close leaves it usable and registered.
		 * On a storage shutdown the writer is rolled back instead: the storage cannot receive these changes any
		 * more, so the files stay at their last commit. The instance is unusable from the start of the shutdown,
		 * even if releasing its resources fails.
		 */
		@Override
		public void internalDispose(final boolean removed) throws IOException
		{
			synchronized(this.gigaMap)
			{
				if(removed)
				{
					if(!this.removed)
					{
						this.markUnstoredBeforeRemoval();
						this.close();
						this.removed = true;
					}
					return;
				}

				this.shutDown = true;
				final IndexWriter writer = this.writer;
				this.writer = null;
				Throwable failure = closeInto(writer == null ? null : writer::rollback, null);
				try
				{
					this.close();
				}
				catch(final Throwable t)
				{
					if(failure == null)
					{
						failure = t;
					}
					else if(t instanceof Error)
					{
						t.addSuppressed(failure);
						failure = t;
					}
					else
					{
						failure.addSuppressed(t);
					}
				}
				if(failure != null)
				{
					throw asUnchecked(failure);
				}
			}
		}

		/**
		 * Closing waits for no thread that needs the monitor: searches outside the monitor are not waited for.
		 */
		@Override
		public boolean internalIsRemovedUnderMonitor()
		{
			return true;
		}

		/**
		 * A store that began before the removal may commit after it, and then stores the index as registered. The
		 * files are therefore marked unstored: should the stored map still hold the index after a restart, it is
		 * rebuilt from the entities. A failure is logged and does not stop the removal.
		 */
		private void markUnstoredBeforeRemoval()
		{
			if(this.shutDown || !this.keepsFilesAcrossRestarts())
			{
				// after a shutdown no store can follow; the files of other directories are stored with the map or
				// do not outlive this run
				return;
			}
			try
			{
				this.commitUnstoredMark();
			}
			catch(final IOException | RuntimeException e)
			{
				// e.g. another writer holds the lock: the files are not this index's to trust any more
				LOG.warn(
					"Could not mark the files of a removed Lucene index as not stored; if a store of its GigaMap began"
					+ " before the removal and commits after it, and the storage restarts then, the index may miss"
					+ " entities. Call GigaMap.reindex() in that case.", e
				);
			}
		}

		/**
		 * Marks the files of an external directory unstored, together with the pending changes. A closed index is
		 * marked by a writer of its own instead of being opened, which could rebuild it from the entities first.
		 * <p>
		 * Must be called while holding the {@code this.gigaMap} monitor.
		 */
		private void commitUnstoredMark() throws IOException
		{
			this.discardUnusableWriter();
			if(this.writer != null)
			{
				// setting the commit data counts as a change, so this commits even without pending documents
				this.writer.setLiveCommitData(UNSTORED.entrySet());
				this.internalCommit();
				this.committedWrites   = this.writeCounter;
				this.committedUnstored = true;
				return;
			}
			if(!this.mayHoldIndexFiles())
			{
				return;
			}
			final Directory directory = this.createDirectory();
			try
			{
				if(DirectoryReader.indexExists(directory))
				{
					try(final IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig()))
					{
						writer.setLiveCommitData(UNSTORED.entrySet());
						writer.commit();
					}
					this.committedUnstored = true;
				}
			}
			finally
			{
				directory.close();
			}
		}

		private boolean isDetached()
		{
			return this.removed || this.shutDown;
		}

		private void ensureUsable()
		{
			if(this.removed)
			{
				throw new IllegalStateException(
					"This Lucene index was removed from its GigaMap and cannot be used any more."
				);
			}
			if(this.shutDown)
			{
				throw new IllegalStateException(
					"This Lucene index was shut down with its storage and cannot be used any more; after a restart,"
					+ " get the index from the loaded GigaMap again."
				);
			}
		}

		@Override
		public void changeIndexLocation(final IndexLocation location)
		{
			notNull(location);
			synchronized(this.gigaMap)
			{
				final GigaMap.Internal<E> parent = (GigaMap.Internal<E>)this.gigaMap;
				try
				{
					// may release the monitor while waiting for foreign readers, so read the context after it
					parent.internalEnsureMutability();
				}
				catch(final IllegalStateException e)
				{
					throw new IllegalStateException("Cannot change the Lucene index location: the GigaMap is not mutable.", e);
				}
				// after the wait above, which may release the monitor
				this.ensureUsable();

				final LuceneContext<E>  current = this.context;
				if(current.getClass() != LuceneContext.Default.class)
				{
					// The context is replaced by a copy; a custom implementation, including a subclass of
					// the default one (e.g. overriding autoCommit()), cannot be copied without losing
					// whatever else it holds or does, and would be stored that way.
					throw new UnsupportedOperationException(
						"Cannot change the Lucene index location: the context " + current.getClass().getName()
						+ " cannot be copied."
					);
				}
				final DirectoryCreator  creator = current.directoryCreator();
				if(!(creator instanceof DirectoryCreator.MMapDirectoryCreator))
				{
					throw new IllegalStateException(
						"The Lucene index keeps no files in a directory (" + (creator == null
							? "graph directory" : creator.getClass().getName()) + "), so it has no location."
					);
				}
				// the resolved directory of this instance stays: the new location applies from the next load
				final DirectoryCreator.MMapDirectoryCreator mmap = (DirectoryCreator.MMapDirectoryCreator)creator;
				if(location.equals(mmap.location()))
				{
					return;
				}

				this.context = LuceneContext.New(
					mmap.withLocation(location)  ,
					current.analyzerCreator()    ,
					current.documentPopulator()  ,
					current.autoCommit()
				);

				// A location change is no entity mutation, so nothing else flags the path from the map to
				// this group: it must mark itself and report to the map's index groups, or the next store
				// skips the new context.
				this.markStateChangeInstance();
				parent.internalReportIndexGroupStateChange(this);
			}
		}

        private int defaultMaxResults()
        {
			return XMath.cap_int(this.gigaMap.size());
        }

        /**
         * Ensures the write side is initialized: {@link Default#directory}, {@link Default#analyzer} and
         * {@link Default#writer}. Deliberately does <b>not</b> touch {@link Default#reader} or
         * {@link Default#searcher}: reopening the near-real-time reader per mutation rebuilt reader and
         * searcher once per document, which dominated ingest cost. Write paths therefore only mark the
         * reader stale (see {@link Default#readerStale}); the reopen is deferred to the next search.
         * <p>
         * A failed initialization leaves no state behind: the fields are published only once the writer
         * exists, so the next call retries instead of operating on a half-initialized index.
         * <p>
         * Must be called while holding the {@code this.gigaMap} monitor.
         *
         * @return whether opening rebuilt the index from the map's entities, which happens once, for an
         *         index whose directory holds no index files after a load or close(), that is marked unstored
         *         after a load, that was reloaded, whose last rebuild failed, or whose writer Lucene closed after
         *         a fatal error; the caller's own entity is then already indexed
         */
        private boolean ensureWriter() throws IOException
        {
            this.discardUnusableWriter();
            if(this.writer != null)
            {
                return false;
            }
            this.ensureUsable();

            final Directory directory = this.createDirectory();

            Analyzer      analyzer    = null;
            IndexWriter   indexWriter = null;
            final boolean filesMissing;
            try
            {
                analyzer = this.context.analyzerCreator().createAnalyzer();

                // An index whose directory holds no Lucene index after a load or close() (a misbound or new
                // location, deleted files, or a directory that is never persisted) would otherwise open empty
                // and silently miss every existing entity: Lucene creates a new index when none exists. Not
                // for a newly registered index, which back-fills itself, nor for a graph directory, which
                // lives in the storage.
                filesMissing = this.checkFilesOnOpen
                    && !this.usesGraphDirectory()
                    && !DirectoryReader.indexExists(directory)
                ;
                if(this.rejectExistingIndex && !this.usesGraphDirectory())
                {
                    rejectExistingIndex(directory);
                }
                final IndexWriterConfig writerConfig = new IndexWriterConfig(analyzer);
                if(this.usesGraphDirectory())
                {
                    // GraphDirectory stores index data in the persistent fileEntries map.
                    // ConcurrentMergeScheduler would modify that map from background threads,
                    // racing with GigaMap#store serialization. SerialMergeScheduler ensures
                    // merges run on the caller's thread, which holds the GigaMap lock.
                    writerConfig.setMergeScheduler(new SerialMergeScheduler());
                }
                indexWriter = new IndexWriter(
                    directory,
                    writerConfig
                );
                if(this.rejectExistingIndex && !this.usesGraphDirectory() && indexWriter.getDocStats().maxDoc > 0)
                {
                    // written by another writer after the check above released the lock
                    throw existingIndexException(directory);
                }
            }
            catch(final Throwable t)
            {
                // e.g. the writer lock is held elsewhere: discard what was created so far instead of
                // leaking it, and let the caller decide whether to retry.
                if(indexWriter != null)
                {
                    try
                    {
                        indexWriter.rollback();
                    }
                    catch(final Throwable rollbackFailure)
                    {
                        t.addSuppressed(rollbackFailure);
                    }
                }
                IOUtils.closeWhileHandlingException(analyzer, directory);
                throw t;
            }

            this.directory = directory;
            this.analyzer  = analyzer;
            this.writer    = indexWriter;

            // only the first open after a load or close() is checked
            this.checkFilesOnOpen    = false;
            this.rejectExistingIndex = false;
            final boolean checkUnstored = this.checkUnstoredOnOpen && !this.usesGraphDirectory();
            this.checkUnstoredOnOpen = false;
            if(this.rebuildOnOpen)
            {
                return this.rebuildAfterFailure(indexWriter);
            }
            if(!filesMissing && checkUnstored && isMarkedUnstored(indexWriter))
            {
                return this.rebuildUnstored(indexWriter);
            }
            if(!filesMissing || this.gigaMap.isEmpty())
            {
                return false;
            }

            if(this.context.directoryCreator() instanceof DirectoryCreator.ByteBuffersDirectoryCreator)
            {
                // expected: this directory is never persisted
                LOG.info(
                    "Rebuilding the in-memory Lucene index of a GigaMap with {} entities from the entities.",
                    this.gigaMap.size()
                );
            }
            else
            {
                LOG.warn(
                    "Lucene index of a GigaMap with {} entities found no index files in {}; rebuilding it from"
                    + " the entities.", this.gigaMap.size(), directory
                );
            }
            try
            {
                this.gigaMap.iterateIndexed(this::backfillDocument);
                this.optCommit();
            }
            catch(final Throwable t)
            {
                // A partial rebuild must not stay in use: discard it and check again on the next open.
                this.discardWriter(t);
                this.checkFilesOnOpen = true;
                throw t;
            }
            return true;
        }

        /**
         * Rebuilds the just opened index from the map's entities after a failed rebuild, a reload or a fatal
         * error, replacing whatever its directory holds. Clears {@link Default#rebuildOnOpen} only on success.
         */
        private boolean rebuildAfterFailure(final IndexWriter indexWriter) throws IOException
        {
            LOG.warn(
                "Lucene index of a GigaMap with {} entities is rebuilt from the entities, because it was"
                + " reloaded, its last rebuild failed, or a fatal error closed its writer.", this.gigaMap.size()
            );
            try
            {
                indexWriter.deleteAll();
                this.noteWrite();
                this.gigaMap.iterateIndexed(this::backfillDocument);
                // also commit for an empty map, so the deleteAll itself is flushed
                this.optCommit();
            }
            catch(final Throwable t)
            {
                // still no valid index: discard this attempt too and rebuild again on the next open
                this.discardWriter(t);
                throw t;
            }
            this.rebuildOnOpen = false;
            this.missedWrite   = false;
            return true;
        }

        /**
         * Rebuilds the just opened index from the map's entities after a load, because its last commit may hold
         * changes the storage does not have (committed eagerly, explicitly or by a store whose storage commit
         * did not happen): their entity ids may be reused by other entities.
         */
        private boolean rebuildUnstored(final IndexWriter indexWriter) throws IOException
        {
            LOG.warn(
                "Lucene index of a GigaMap with {} entities holds changes that were not stored with the map; it is"
                + " rebuilt from the entities.", this.gigaMap.size()
            );
            try
            {
                indexWriter.deleteAll();
                this.noteWrite();
                this.gigaMap.iterateIndexed(this::backfillDocument);
                this.optCommit();
            }
            catch(final Throwable t)
            {
                // the files must not be used: rebuild on the next open, and fail the next store until then
                this.discardWriter(t);
                this.rebuildOnOpen = true;
                throw t;
            }
            return true;
        }

        private static boolean isMarkedUnstored(final IndexWriter indexWriter)
        {
            final Iterable<Map.Entry<String, String>> commitData = indexWriter.getLiveCommitData();
            if(commitData != null)
            {
                for(final Map.Entry<String, String> entry : commitData)
                {
                    if(UNSTORED_KEY.equals(entry.getKey()))
                    {
                        return "true".equals(entry.getValue());
                    }
                }
            }
            return false;
        }

        /**
         * Fails if the directory already holds an index with documents. Checked under the directory's write lock
         * and before a writer opens, which would delete files of that index it does not reference.
         */
        private static void rejectExistingIndex(final Directory directory) throws IOException
        {
            try(final Lock lock = directory.obtainLock(IndexWriter.WRITE_LOCK_NAME))
            {
                if(DirectoryReader.indexExists(directory)
                    && SegmentInfos.readLatestCommit(directory).totalMaxDoc() > 0
                )
                {
                    throw existingIndexException(directory);
                }
            }
        }

        private static IllegalStateException existingIndexException(final Directory directory)
        {
            return new IllegalStateException(
                "The directory " + directory + " already holds a Lucene index with documents. Delete it, or"
                + " register the index on another location."
            );
        }

        /**
         * Discards a writer that must not be used any more, so that the index is rebuilt on the next open: one from
         * before a reload, or one Lucene closed after a fatal error, e.g. a full disk. The latter never works
         * again and lost its uncommitted changes.
         * <p>
         * Must be called while holding the {@code this.gigaMap} monitor.
         */
        private void discardUnusableWriter()
        {
            if(this.writer != null && (this.reloadedWhileOpen || !this.writer.isOpen()))
            {
                if(!this.writer.isOpen())
                {
                    this.rebuildOnOpen = true;
                }
                final IOException failure = new IOException("The writer of a Lucene index could not be discarded.");
                this.discardWriter(failure);
                if(failure.getSuppressed().length > 0)
                {
                    LOG.warn("Failure while discarding the writer of a Lucene index.", failure);
                }
            }
            this.reloadedWhileOpen = false;
        }

        /**
         * Discards the open writer with all its uncommitted changes, and the reader, analyzer and directory
         * that belong to it, so that the next operation opens the index anew. Failures while discarding are
         * added to the given one as suppressed.
         * <p>
         * Must be called while holding the {@code this.gigaMap} monitor.
         */
        private void discardWriter(final Throwable failure)
        {
            final IndexWriter     writer    = this.writer   ;
            final DirectoryReader reader    = this.reader   ;
            final Analyzer        analyzer  = this.analyzer ;
            final Directory       directory = this.directory;

            this.writer      = null;
            this.reader      = null;
            this.searcher    = null;
            this.analyzer    = null;
            this.directory   = null;
            this.readerStale = false;

            if(writer != null)
            {
                try
                {
                    writer.rollback();
                }
                catch(final Throwable rollbackFailure)
                {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            try
            {
                // closes all of them even if one fails, and reports the others as suppressed
                IOUtils.close(reader, analyzer, directory);
            }
            catch(final Throwable closeFailure)
            {
                failure.addSuppressed(closeFailure);
            }
        }

        /**
         * Ensures {@link Default#searcher} reflects all writer mutations performed so far, opening the
         * near-real-time reader on first use and reopening it only when a mutation marked it stale. This is
         * the read-path counterpart of {@link Default#ensureWriter()} and the only place where the reader is
         * (re)opened.
         * <p>
         * Read-your-writes is preserved: a reader opened from the writer includes buffered, uncommitted
         * changes, and {@link DirectoryReader#openIfChanged(DirectoryReader)} on such a writer-derived reader
         * performs the same near-real-time reopen the write path used to do eagerly. Only the timing moves
         * from per-write to next-read.
         * <p>
         * Must be called while holding the {@code this.gigaMap} monitor.
         */
        private void refreshReaderIfNeeded() throws IOException
        {
            // a read can be the very first operation on this index, so the writer may not exist yet.
            // This also initializes the analyzer, which the query-string read paths use.
            this.ensureWriter();

            if(this.reader != null && !this.readerStale)
            {
                // no mutation since the last refresh, so the current searcher is up to date.
                return;
            }

            if(this.reader == null)
            {
                // first read after initialization or after close(): a reader opened from the writer already
                // reflects everything written so far, so no additional reopen is needed.
                this.searcher = new IndexSearcher(
                    this.reader = DirectoryReader.open(this.writer)
                );
            }
            else
            {
                final DirectoryReader newReader = DirectoryReader.openIfChanged(this.reader);
                if(newReader != null && newReader != this.reader)
                {
                    final DirectoryReader supersededReader = this.reader;
                    this.searcher = new IndexSearcher(
                        this.reader = newReader
                    );

                    // closed only after the new reader is published: a failing close must not leak the
                    // reader that was just opened, and it leaves the index on the up-to-date one.
                    supersededReader.close();
                }
            }

            // cleared only after a successful (re)open, so an IOException leaves the index stale and the
            // next search retries.
            this.readerStale = false;
        }

		// Whether this index trusts its files after a restart, so that they must be marked unstored while the
		// storage lacks what they hold: not a graph directory, which is stored with the map, nor a ByteBuffers
		// directory, which is rebuilt on every start.
		private boolean keepsFilesAcrossRestarts()
		{
			return !this.usesGraphDirectory()
				&& !(this.context.directoryCreator() instanceof DirectoryCreator.ByteBuffersDirectoryCreator)
			;
		}

		private boolean usesGraphDirectory()
		{
			return this.context.directoryCreator() == null;
		}

		// False if an MMap location has no directory: opening one there would create it.
		private boolean mayHoldIndexFiles()
		{
			if(!(this.context.directoryCreator() instanceof DirectoryCreator.MMapDirectoryCreator))
			{
				return true;
			}
			this.resolveLocation();
			return Files.isDirectory(this.resolvedDirectory);
		}

		private Directory createDirectory()
		{
			if(this.usesGraphDirectory())
			{
				return new GraphDirectory();
			}
			final DirectoryCreator creator = this.context.directoryCreator();
			if(creator instanceof DirectoryCreator.MMapDirectoryCreator)
			{
				this.resolveLocation(); // no-op after registration or load, which resolve it
				return ((DirectoryCreator.MMapDirectoryCreator)creator).createDirectory(this.resolvedDirectory);
			}
			return creator.createDirectory();
		}

		/**
		 * Called by the type handler's {@code complete} when this index is loaded: resolves its location on
		 * the loading thread and arms the check for missing index files on the first open.
		 */
		void initializeAfterLoad()
		{
			// attached to a map again, also when a reload reuses a removed or shut-down instance
			this.removed             = false;
			this.shutDown            = false;
			this.checkUnstoredOnOpen = true;
			this.checkFilesOnOpen    = true;
			if(!this.usesGraphDirectory() && (this.writer != null || this.writeCounter > 0))
			{
				// Reloaded in the same run. staleStore is kept: the map may not have been reloaded with the index,
				// so it may still be ahead of the storage. The reload counts as a stored change: a store that began
				// before it and commits later writes a state the rebuilt index does not have, see onStorageCommit.
				this.storedWrites      = ++this.writeCounter;
				this.rebuildOnOpen     = true;
				this.reloadedWhileOpen = this.writer != null;
			}
			this.resolveLocation();
		}

		/**
		 * Resolves the location of an MMap creator once for this instance. Called when the index is
		 * registered ({@link #internalOnRegistered()}) and when it is loaded (its type handler's
		 * {@code complete}), on that thread. For an unbound name this throws, naming the name; there is
		 * no fallback to the stored path.
		 */
		void resolveLocation()
		{
			if(this.resolvedDirectory != null)
			{
				return;
			}
			final DirectoryCreator creator = this.context.directoryCreator();
			if(creator instanceof DirectoryCreator.MMapDirectoryCreator)
			{
				try
				{
					this.resolvedDirectory = ((DirectoryCreator.MMapDirectoryCreator)creator).location().resolve();
				}
				catch(final IllegalStateException e)
				{
					throw new IllegalStateException("Lucene index: " + e.getMessage(), e);
				}
			}
		}

        private void optCommit() throws IOException
        {
            if(this.context.autoCommit())
            {
                this.commitChanges();
            }

			this.markStateChangeChildren();
        }

        // Counts a change of the writer's documents. Must be called while holding the this.gigaMap monitor.
        private void noteWrite()
        {
            this.writeCounter++;
            this.readerStale = true;
        }

        /**
         * Commits the writer's changes, if there are any. For a directory kept across restarts the commit is marked
         * unstored: only {@link #onStorageCommit(long)}, after a storage commit, marks it stored. Whether there are
         * changes is decided by {@link #writeCounter}, not by the writer, which also counts a finished background
         * merge and setting the commit data as changes.
         * <p>
         * Must be called while holding the {@code this.gigaMap} monitor, with the writer open.
         */
        private void commitChanges() throws IOException
        {
            if(!this.keepsFilesAcrossRestarts())
            {
                this.internalCommit();
                this.committedWrites = this.writeCounter;
                return;
            }
            if(this.writeCounter == this.committedWrites)
            {
                return;
            }
            this.writer.setLiveCommitData(UNSTORED.entrySet());
            this.internalCommit();
            this.committedWrites   = this.writeCounter;
            this.committedUnstored = true;
        }

        /**
         * Phase 1 of keeping an external directory consistent with the storage, on every store of the
         * {@link GigaMap}, under its monitor: commits the pending changes (marked unstored) and lets the storer
         * mark the commit stored once its storage commit succeeded. A store after a shutdown fails: it would store
         * a map whose index can no longer follow it.
         */
        @Override
        public void internalPrepareStore(final Storer storer)
        {
            synchronized(this.gigaMap)
            {
                if(this.removed)
                {
                    return;
                }
                if(this.shutDown)
                {
                    throw new IllegalStateException(
                        "The GigaMap cannot be stored: its Lucene index was shut down with the storage."
                    );
                }
                if(this.usesGraphDirectory())
                {
                    return;
                }
                try
                {
                    // An index whose last rebuild failed, or whose writer Lucene closed after a fatal error, is
                    // rebuilt first: its files miss changes. If that rebuild fails, the store fails.
                    if(this.rebuildOnOpen || this.writer != null)
                    {
                        this.ensureWriter();
                    }
                    if((this.staleStore || this.missedWrite) && !this.committedUnstored && this.keepsFilesAcrossRestarts())
                    {
                        // Marking the files failed when the older store committed, or a write failed since the files
                        // were marked stored: mark them now, or fail this store.
                        this.commitUnstoredMark();
                    }
                    if(this.writer != null || this.committedUnstored && this.reopenToMarkStored())
                    {
                        this.commitChanges();
                    }
                    if(this.keepsFilesAcrossRestarts())
                    {
                        // also without changes: this store may commit after a newer one, see onStorageCommit
                        final long token = this.writeCounter;
                        storer.registerCommitListener(() -> this.onStorageCommit(token));
                    }
                }
                catch(final IOException e)
                {
                    throw new IORuntimeException(e);
                }
            }
        }

        /**
         * Reopens the writer closed after an unstored commit, so that this store can mark that commit stored.
         * Best effort: if the index cannot be opened, its files stay marked unstored, which costs a rebuild after
         * a restart, not the store.
         */
        private boolean reopenToMarkStored()
        {
            try
            {
                this.ensureWriter();
                return true;
            }
            catch(final IOException | RuntimeException e)
            {
                LOG.warn(
                    "Could not reopen the Lucene index of a GigaMap to mark it stored; it is rebuilt from the"
                    + " entities after the next restart.", e
                );
                return false;
            }
        }

        /**
         * Phase 2: called after the storage commit of a store whose phase 1 saw {@code token} changes. Marks the
         * last commit stored if it still holds exactly these changes: the index is usable, its writer is open, no
         * change came since, and all of them are committed. Otherwise the files stay marked unstored, which costs
         * a rebuild after a restart. If a newer store committed before this one, the storage is back at this
         * store's older state, and files already marked stored are marked unstored again, also after a shutdown
         * released the index. The same holds if the index was reloaded since this store began. A failure is
         * logged, not thrown: the store itself succeeded.
         * <p>
         * The order of these calls is taken for the order of the storage commits. Two stores that commit at the
         * same time may be notified in the other order, and a crash between an older store's commit and this call
         * leaves the files marked stored.
         */
        private void onStorageCommit(final long token)
        {
            synchronized(this.gigaMap)
            {
                if(this.removed)
                {
                    return;
                }
                if(token < this.storedWrites)
                {
                    this.staleStore = true;
                    this.markUnstoredAfterStaleStore();
                    return;
                }
                this.storedWrites = token;
                if(this.staleStore
                    || this.missedWrite
                    || this.writer == null
                    || !this.committedUnstored
                    || this.writeCounter    != token
                    || this.committedWrites != token
                )
                {
                    return;
                }
                try
                {
                    this.writer.setLiveCommitData(STORED.entrySet());
                    this.internalCommit();
                    this.committedUnstored = false;
                }
                catch(final IOException | RuntimeException e)
                {
                    // or a later commit, e.g. by close(), would still write the mark
                    this.writer.setLiveCommitData(UNSTORED.entrySet());
                    LOG.warn(
                        "Could not mark the Lucene index of a GigaMap as stored; it is rebuilt from the entities"
                        + " after the next restart.", e
                    );
                }
            }
        }

        private void markUnstoredAfterStaleStore()
        {
            if(this.committedUnstored)
            {
                return;
            }
            try
            {
                this.commitUnstoredMark();
            }
            catch(final IOException | RuntimeException e)
            {
                LOG.warn(
                    "A store of a GigaMap committed after a newer one or after a reload, and its Lucene index could not"
                    + " be marked as not stored. The next store of the GigaMap tries again; if the storage restarts before, the index"
                    + " may hold documents of entities the storage does not have. Call GigaMap.reindex() in that case.", e
                );
            }
        }

        /**
         * Couples the Lucene commit of a graph directory to the {@link GigaMap} store boundary when
         * {@link LuceneContext#autoCommit()} is {@code false}: invoked by
         * {@link BinaryHandlerLuceneIndexDefault#store} right before the index is serialized,
         * it flushes and commits any pending writer changes, which populates the
         * {@link Default#fileEntries} map before it is read for serialization. An external directory is
         * committed earlier, in {@link #internalPrepareStore(Storer)}.
         * <p>
         * No-op when {@code autoCommit()} is {@code true} (the eager commits already ran), when
         * the writer has not been initialized yet, or when there are no uncommitted changes.
         * <p>
         * An index whose last rebuild failed is rebuilt first: its files miss the changes that were
         * discarded with the failed rebuild, and the mark to rebuild it does not survive a restart. If
         * that rebuild fails, the store fails.
         */
        void internalCommitOnStore()
        {
            synchronized(this.gigaMap)
            {
                if(this.isDetached() || !this.usesGraphDirectory() || this.context.autoCommit())
                {
                    return;
                }
                try
                {
                    if(this.rebuildOnOpen || this.writer != null)
                    {
                        this.ensureWriter();
                    }
                    if(this.writer != null && this.writer.hasUncommittedChanges())
                    {
                        this.internalCommit();
                    }
                }
                catch(final IOException e)
                {
                    throw new IORuntimeException(e);
                }
            }
        }

        private void internalCommit() throws IOException
        {
            this.writer.flush();
            this.writer.commit();
        }


		/**
		 * {@link Directory} implementation which stores index data inside {@link Default#fileEntries}.
		 * <p>
		 * This connects the lucene data with the persistent object graph.
		 */
		class GraphDirectory extends BaseDirectory
		{
			private final AtomicLong fileNameCounter = new AtomicLong();

			public GraphDirectory()
			{
				super(new TransientSingleInstanceLockFactory());
			}

			ConcurrentHashMap<String, FileEntry> fileEntries()
			{
				if(LuceneIndex.Default.this.fileEntries == null)
				{
					LuceneIndex.Default.this.fileEntries = new ConcurrentHashMap<>();
				}
				return LuceneIndex.Default.this.fileEntries;
			}

			@Override
			public String[] listAll() throws IOException
			{
				this.ensureOpen();

				return this.fileEntries().keySet().stream().sorted().toArray(String[]::new);
			}

			@Override
			public void deleteFile(final String name) throws IOException
			{
				this.ensureOpen();

				final FileEntry removed = this.fileEntries().remove(name);
				if(removed == null)
				{
					throw new NoSuchFileException(name);
				}
			}

			@Override
			public long fileLength(final String name) throws IOException
			{
				this.ensureOpen();

				final FileEntry file = this.fileEntries().get(name);
				if(file == null)
				{
					throw new NoSuchFileException(name);
				}
				return file.length();
			}

			@Override
			public IndexOutput createOutput(final String name, final IOContext context) throws IOException
			{
				this.ensureOpen();

				final FileEntry e = new FileEntry(name);
				if(this.fileEntries().putIfAbsent(name, e) != null)
				{
					throw new FileAlreadyExistsException("File already exists: " + name);
				}
				return e.createOutput();
			}

			@Override
			public IndexOutput createTempOutput(final String prefix, final String suffix, final IOContext context)
				throws IOException
			{
				this.ensureOpen();

				final ConcurrentHashMap<String, FileEntry> fileEntries = this.fileEntries();
				while(true)
				{
					final String tempFileName = suffix + "_" + Long.toString(this.fileNameCounter.getAndIncrement(), Character.MAX_RADIX);
					final String name = IndexFileNames.segmentFileName(prefix, tempFileName, "tmp");
					final FileEntry e = new FileEntry(name);
					if(fileEntries.putIfAbsent(name, e) == null)
					{
						return e.createOutput();
					}
				}
			}

			@Override
			public void rename(final String source, final String dest) throws IOException
			{
				this.ensureOpen();

				final ConcurrentHashMap<String, FileEntry> fileEntries = this.fileEntries();
				final FileEntry file = fileEntries.get(source);
				if(file == null)
				{
					throw new NoSuchFileException(source);
				}
				if(fileEntries.putIfAbsent(dest, file) != null)
				{
					throw new FileAlreadyExistsException(dest);
				}
				if(!fileEntries.remove(source, file))
				{
					throw new IllegalStateException("File was unexpectedly replaced: " + source);
				}
				fileEntries.remove(source);
			}

			@Override
			public void sync(final Collection<String> names) throws IOException
			{
				this.ensureOpen();
			}

			@Override
			public void syncMetaData() throws IOException
			{
				this.ensureOpen();
			}

			@Override
			public IndexInput openInput(final String name, final IOContext context) throws IOException
			{
				this.ensureOpen();
				final FileEntry e = this.fileEntries().get(name);
				if(e == null)
				{
					throw new NoSuchFileException(name);
				}
				else
				{
					return e.openInput();
				}
			}

			@Override
			public void close()
			{
				// no-op
			}

			@Override
			public Set<String> getPendingDeletions()
			{
				return Collections.emptySet();
			}

		}


		static final class FileEntry
		{
			private final String        fileName    ;

			private volatile IndexInput content     ;
			private volatile long       cachedLength;

			FileEntry(final String name)
			{
				this.fileName = name;
			}

			long length()
			{
				// We return 0 length until the IndexOutput is closed and flushed.
				return this.cachedLength;
			}

			IndexInput openInput() throws IOException
			{
				final IndexInput local = this.content;
				if(local == null)
				{
					throw new AccessDeniedException("Can't open a file still open for writing: " + this.fileName);
				}

				return local.clone();
			}

			IndexOutput createOutput() throws IOException
			{
				if(this.content != null)
				{
					throw new IOException("Can only write to a file once: " + this.fileName);
				}

				final String clazzName = ByteBuffersDirectory.class.getSimpleName();
				final String outputName = String.format(Locale.ROOT, "%s output (file=%s)", clazzName, this.fileName);

				return new ByteBuffersIndexOutput(
					new ByteBuffersDataOutput(),
					outputName,
					this.fileName,
					new CRC32(),
					(output) ->
					{
						this.content = this.outputToInput(output);
						this.cachedLength = output.size();
					}
				);
			}

			IndexInput outputToInput(final ByteBuffersDataOutput output)
			{
				final ByteBuffersDataInput dataInput = output.toDataInput();
				final String inputName =
					String.format(
						Locale.ROOT,
						"%s (file=%s, buffers=%s)",
						ByteBuffersIndexInput.class.getSimpleName(),
						this.fileName,
						dataInput
					);
				return new ByteBuffersIndexInput(dataInput, inputName);
			}

		}


		static class TransientSingleInstanceLockFactory extends LockFactory
		{
			private transient volatile SingleInstanceLockFactory lockFactory;

			public TransientSingleInstanceLockFactory()
			{
				super();
			}

			private LockFactory lockFactory()
			{
				/*
				 * Double-checked locking to reduce the overhead of acquiring a lock
				 * by testing the locking criterion.
				 * The field (this.lockFactory) has to be volatile.
				 */
				SingleInstanceLockFactory lockFactory = this.lockFactory;
				if(lockFactory == null)
				{
					synchronized(this)
					{
						if((lockFactory = this.lockFactory) == null)
						{
							lockFactory = this.lockFactory = new SingleInstanceLockFactory();
						}
					}
				}
				return lockFactory;
			}

			@Override
			public Lock obtainLock(final Directory dir, final String lockName) throws IOException
			{
				return this.lockFactory().obtainLock(dir, lockName);
			}

		}
		
	}
	
	/**
	 * Creates a new instance of {@code LuceneIndex.Category} for the specified {@code LuceneContext}.
	 * This method facilitates the creation of a category associated with a given context.
	 *
	 * @param <E> the type of the entities managed by this category
	 * @param context the {@code LuceneContext} instance to be associated with the category
	 * @return a new {@code LuceneIndex.Category} instance bound to the specified context
	 */
	public static <E> Category<E> Category(final LuceneContext<E> context)
	{
		return new Category.Default<>(
			notNull(context)
		);
	}
	
	
	public interface Category<E> extends IndexCategory<E, LuceneIndex<E>>
	{
		@Override
		public Class<LuceneIndex<E>> indexType();
		
		
		public class Default<E> implements Category<E>
		{
			private final LuceneContext<E> context;
			
			
			///////////////////////////////////////////////////////////////////////////
			// constructors //
			/////////////////
			
			Default(final LuceneContext<E> context)
			{
				super();
				this.context = context;
			}
			
			
			
			///////////////////////////////////////////////////////////////////////////
			// methods //
			////////////
			
			@SuppressWarnings({ "unchecked", "rawtypes" })
			@Override
			public Class<LuceneIndex<E>> indexType()
			{
				return (Class)LuceneIndex.class;
			}
			
			@Override
			public Internal<E> createIndexGroup(final GigaMap<E> gigaMap)
			{
				return new LuceneIndex.Default<>(gigaMap, this.context);
			}
			
		}
		
	}
	
}
