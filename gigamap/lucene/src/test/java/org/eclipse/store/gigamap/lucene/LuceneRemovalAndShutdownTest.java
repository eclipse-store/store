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

import static org.eclipse.store.gigamap.lucene.LuceneLifecycleFixtures.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.store.gigamap.types.GigaIndices;
import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.IndexGroup;
import org.eclipse.store.gigamap.types.IndexLocation;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.DelegatingAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.store.MMapDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Removing a {@link LuceneIndex} from its map and the release by a storage shutdown are final: the instance
 * is unusable (searches, {@link LuceneIndex#commit()} and changing its location fail with an
 * {@link IllegalStateException}), never reopens its writer and holds no write lock; the map keeps working
 * without it. A plain {@link LuceneIndex#close()} stays reusable and loses nothing. A removal that fails
 * leaves the index registered and usable, and even a broken or externally locked index can be removed.
 */
class LuceneRemovalAndShutdownTest
{
	private static final TextIndexer TEXT = new TextIndexer();

	// parts of the failure messages; an AlreadyClosedException of a closed Lucene reader carries none of them
	private static final String UNUSABLE             = "cannot be used any more";
	private static final String REMOVED              = "was removed from its GigaMap";
	private static final String SHUT_DOWN            = "was shut down with its storage";
	private static final String STORE_AFTER_SHUTDOWN = "its Lucene index was shut down with the storage";

	@TempDir
	Path temp;

	@AfterEach
	void reset()
	{
		CountingPopulator.reset();
		FailingDirectoryCreator.FAIL_CLOSE.set(false);
		FailingDirectoryCreator.FAIL_SYNC.set(false);
		FailingCloseAnalyzerCreator.FAIL_CLOSE.set(false);
		FailingCloseAnalyzerCreator.ON_CLOSE.set(null);
	}


	///////////////////////////////////////////////////////////////////////////
	// removal //
	////////////

	@Test
	void removedIndexIsUnusableAndHoldsNoLock() throws Exception
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
		map.add(new Doc("alpha"));
		assertEquals(1, index.search("text:alpha").size());

		assertTrue(removeLucene(map));

		assertUnusable(index);
		assertFailsWith(REMOVED, () -> index.search("text:alpha"));
		assertDoesNotThrow(() -> openWriter(dir), "the failed calls must not have reopened the writer");
	}

	@Test
	void writesInsideTheRemovalWindowAreIgnoredAndTheMapKeepsWorking() throws Exception
	{
		// the index is disposed but still registered: the state between the two parts of a removal
		final Path dir = this.temp.resolve("lucene");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.temp.resolve("storage")))
		{
			final GigaMap<Doc>     map   = newMap();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
			manager.setRoot(map);
			final long alpha = map.add(new Doc("alpha"));
			manager.storeRoot();

			((IndexGroup.Internal<Doc>)index).internalDispose(true);

			final long beta = map.add(new Doc("beta"));
			map.addAll(List.of(new Doc("c1"), new Doc("c2")));
			map.set(alpha, new Doc("delta"));
			map.update(map.get(beta), d -> d.text = "epsilon");
			map.removeById(beta);
			map.reindex();
			map.store();
			assertEquals(List.of("delta"), bitmap(map, "delta"));
			assertEquals(List.of("c1"), bitmap(map, "c1"));
			assertEquals(List.of(), bitmap(map, "epsilon"));
			map.removeAll();
			map.store();
			assertEquals(0, map.size());

			assertUnusable(index);
			assertDoesNotThrow(() -> openWriter(dir), "no write reopened the writer");

			assertTrue(removeLucene(map));
			assertNull(map.index().get(LuceneIndex.class));
		}
	}

	@Test
	void theRemovalDisposesAndDeregistersUnderOneHoldOfTheMonitor()
	{
		final GigaMap<Doc> map = newMap();
		map.index().register(LuceneIndex.Category(LuceneContext.New(
			null, new FailingCloseAnalyzerCreator(), new CountingPopulator(), false
		)));
		map.add(new Doc("alpha"));

		// Otherwise a store between the two steps saves the index as registered, without the writes it ignored.
		// The index locks the map for its own close, so the frame that locked it tells.
		final AtomicBoolean heldByRemoval = new AtomicBoolean();
		FailingCloseAnalyzerCreator.ON_CLOSE.set(() ->
		{
			final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(
				new long[]{Thread.currentThread().getId()}, true, false
			)[0];
			for(final MonitorInfo monitor : info.getLockedMonitors())
			{
				if(monitor.getIdentityHashCode() == System.identityHashCode(map)
					&& monitor.getLockedStackFrame().getClassName().startsWith(GigaIndices.class.getName())
				)
				{
					heldByRemoval.set(true);
				}
			}
		});
		assertTrue(removeLucene(map));
		assertTrue(heldByRemoval.get());
	}

	@Test
	void failingRemovalLeavesTheIndexRegisteredAndUsable()
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, new FailingDirectoryCreator(dir), true);
		map.add(new Doc("alpha"));
		assertEquals(1, index.search("text:alpha").size());

		FailingDirectoryCreator.FAIL_CLOSE.set(true);
		assertFailsWith(FailingDirectoryCreator.CLOSE_FAILURE, () -> removeLucene(map));
		assertSame(index, map.index().get(LuceneIndex.class), "a failed removal must leave the index registered");
		assertEquals(List.of("alpha"), texts(index.query("text:alpha")), "a failed removal must leave it usable");

		assertTrue(removeLucene(map));
		assertUnusable(index);
		assertDoesNotThrow(() -> openWriter(dir));
	}

	@Test
	void closedStoredIndexIsMarkedUnstoredByTheRemoval() throws Exception
	{
		final Path dir = this.temp.resolve("lucene");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.temp.resolve("storage")))
		{
			final GigaMap<Doc>     map   = newMap();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			index.close();
			final long stored = generation(dir);
			assertEquals("false", unstoredMark(dir), "precondition: the files are marked stored");

			CountingPopulator.reset();
			assertTrue(removeLucene(map));
			assertEquals("true", unstoredMark(dir), "the removal must mark the files of the closed index unstored");
			assertEquals(stored + 1, generation(dir), "the mark must be the only commit");
			assertEquals(0, CountingPopulator.CALLS.get(), "marking must not open and rebuild the index");
			assertDoesNotThrow(() -> openWriter(dir), "the writer of the mark must be closed");
		}
	}

	@Test
	void indexWhoseRebuildFailsCanStillBeRemoved() throws Exception
	{
		final Path dir = this.temp.resolve("lucene");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.temp.resolve("storage")))
		{
			final GigaMap<Doc> map = newMap();
			register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			map.add(new Doc("beta"));
			manager.storeRoot();
			// the reindex's check pass populates both, its rebuild fails: the index is marked for a rebuild
			CountingPopulator.failAfter(2);
			assertFailsWith(CountingPopulator.FAILURE, map::reindex);
			CountingPopulator.failAlways();
			assertEquals("false", unstoredMark(dir), "precondition: the failed rebuild left the stored files");

			assertTrue(removeLucene(map), "removing a broken index must not depend on rebuilding it");
			assertEquals("true", unstoredMark(dir), "the removal must mark the files unstored anyway");
			assertDoesNotThrow(() -> openWriter(dir));
		}
	}

	@Test
	void closedIndexWhoseLockIsHeldCanStillBeRemoved() throws Exception
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
		map.add(new Doc("alpha"));
		index.close();

		try(final FSDirectory directory = FSDirectory.open(dir);
			final IndexWriter writer    = new IndexWriter(directory, new IndexWriterConfig()))
		{
			assertTrue(removeLucene(map), "the files belong to another writer now, the removal must not fail on them");
		}
		assertNull(map.index().get(LuceneIndex.class));
		assertUnusable(index);
	}

	@Test
	void closedByteBuffersIndexIsRemovedWithoutRebuild()
	{
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.ByteBuffers(), true);
		map.add(new Doc("alpha"));
		map.add(new Doc("beta"));
		map.add(new Doc("gamma"));
		index.close();
		CountingPopulator.reset();

		assertTrue(removeLucene(map));
		assertEquals(0, CountingPopulator.CALLS.get(), "removing an index must not rebuild it");
	}

	@Test
	void removingAClosedIndexWhoseDirectoryWasDeletedDoesNotCreateIt() throws Exception
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
		map.add(new Doc("alpha"));
		index.close();
		try(final Stream<Path> files = Files.list(dir))
		{
			for(final Path file : (Iterable<Path>)files::iterator)
			{
				Files.delete(file);
			}
		}
		Files.delete(dir);

		assertTrue(removeLucene(map));
		assertFalse(Files.exists(dir), "the removal must not create the index directory");
	}


	///////////////////////////////////////////////////////////////////////////
	// shutdown //
	/////////////

	@Test
	void shutDownIndexIsUnusableAndHoldsNoLock()
	{
		final Path             dir = this.temp.resolve("lucene");
		final LuceneIndex<Doc> index;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.temp.resolve("storage")))
		{
			final GigaMap<Doc> map = newMap();
			index = register(map, DirectoryCreator.MMap(dir), true);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			assertEquals(1, index.search("text:alpha", 10).size());
		}

		assertUnusable(index);
		assertFailsWith(SHUT_DOWN, () -> index.search("text:alpha"));
		assertDoesNotThrow(() -> openWriter(dir), "the failed calls must not have reopened the writer");
	}

	@Test
	void releasedIndexIgnoresWritesAndTheMapCannotBeStored() throws Exception
	{
		final Path storage = this.temp.resolve("storage");
		final Path dir     = this.temp.resolve("lucene");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(storage))
		{
			final GigaMap<Doc>     map   = newMap();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
			manager.setRoot(map);
			final long alpha = map.add(new Doc("alpha"));
			final long beta  = map.add(new Doc("beta"));
			manager.storeRoot();

			releaseOnShutdown(map);

			assertUnusable(index);
			final long gamma = map.add(new Doc("gamma"));
			map.update(map.get(alpha), d -> d.text = "delta");
			map.removeById(beta);
			assertEquals(List.of("gamma"), bitmap(map, "gamma"));
			assertEquals(List.of("delta"), bitmap(map, "delta"));
			assertEquals(List.of(), bitmap(map, "beta"));
			assertNotNull(map.get(gamma));
			assertDoesNotThrow(() -> openWriter(dir), "no write reopened the writer");

			// a store after the shutdown would lose the index
			assertFailsWith(STORE_AFTER_SHUTDOWN, map::store);
			assertFailsWith(STORE_AFTER_SHUTDOWN, manager::storeRoot);

			map.removeAll();
			assertEquals(0, map.size());
		}

		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(storage))
		{
			final GigaMap<Doc> map = manager.root();
			assertEquals(2, map.size(), "the storage must hold the state before the shutdown");
			assertEquals(List.of("alpha", "beta"), texts(lucene(map).query("text:alpha OR text:beta")));
		}
	}

	@Test
	void failingShutdownReleaseStillMakesTheIndexUnusable()
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, new FailingDirectoryCreator(dir), true);
		map.add(new Doc("alpha"));
		assertEquals(1, index.search("text:alpha").size());

		FailingDirectoryCreator.FAIL_CLOSE.set(true);
		assertFailsWith(FailingDirectoryCreator.CLOSE_FAILURE, () -> releaseOnShutdown(map));
		assertUnusable(index);
		assertDoesNotThrow(() -> openWriter(dir));
	}

	@Test
	void removalAfterTheShutdownReleaseLeavesTheFiles() throws Exception
	{
		final Path dir = this.temp.resolve("lucene");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.temp.resolve("storage")))
		{
			final GigaMap<Doc>     map   = newMap();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			map.add(new Doc("beta"));
			releaseOnShutdown(map);
			final long released = generation(dir);

			// the rolled back files hold the stored state; the map can no longer be stored, so no store can follow
			assertTrue(removeLucene(map));
			assertEquals(released, generation(dir), "the removal must not commit to the released files");
			assertEquals("false", unstoredMark(dir));
			assertUnusable(index);
			assertDoesNotThrow(() -> openWriter(dir));
		}
	}

	@Test
	void restartGivesANewWorkingIndexAndTheOldOneStaysUnusable()
	{
		final Path storage = this.temp.resolve("storage");
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(storage))
		{
			final GigaMap<Doc> map = newMap();
			register(map, DirectoryCreator.MMap(this.temp.resolve("lucene")), true);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
		}

		final EmbeddedStorageManager manager = EmbeddedStorage.start(storage);
		try
		{
			final GigaMap<Doc>     map   = manager.root();
			final LuceneIndex<Doc> index = lucene(map);
			assertEquals(1, index.search("text:alpha").size());

			manager.shutdown();
			manager.start();

			final GigaMap<Doc>     restartedMap   = manager.root();
			final LuceneIndex<Doc> restartedIndex = lucene(restartedMap);
			assertSame(map, restartedMap);
			assertNotSame(index, restartedIndex, "the restart must create a new index instance");
			assertUnusable(index);
			assertEquals(List.of("alpha"), texts(restartedIndex.query("text:alpha")),
				"the old instance must not hold the lock the new one needs");
		}
		finally
		{
			manager.shutdown();
		}
	}


	///////////////////////////////////////////////////////////////////////////
	// search outside the monitor //
	///////////////////////////////

	@Test
	void searchHeldOutsideTheMonitorFailsAfterTheRemoval() throws Exception
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
		map.add(new Doc("alpha"));

		final BlockedSearch search = BlockedSearch.start(index);
		assertTrue(removeLucene(map));
		assertDoesNotThrow(() -> openWriter(dir), "the removal must release the lock while the search runs");

		// an AlreadyClosedException, which is an IllegalStateException too, would mean a closed reader
		final Throwable failure = search.finish();
		assertInstanceOf(IllegalStateException.class, failure, "the running search must fail");
		assertTrue(failure.getMessage().contains(REMOVED), "the search must fail on the removal: " + failure);
		assertDoesNotThrow(() -> openWriter(dir), "the failed search must not reopen the writer");
	}


	///////////////////////////////////////////////////////////////////////////
	// close //
	//////////

	@Test
	void plainCloseIsReusableWithoutRebuild()
	{
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(this.temp.resolve("lucene")), false);
		map.add(new Doc("alpha"));
		map.add(new Doc("beta"));
		index.close();

		CountingPopulator.reset();
		assertEquals(List.of("alpha", "beta"), texts(index.query("text:alpha OR text:beta")),
			"close() must commit the uncommitted documents");
		assertEquals(0, CountingPopulator.CALLS.get(), "a plain close must not cause a rebuild");
		index.close();
	}

	@Test
	void closeClosesTheWriterEvenIfTheAnalyzerFails()
	{
		final Path             dir   = this.temp.resolve("lucene");
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = map.index().register(LuceneIndex.Category(LuceneContext.New(
			DirectoryCreator.MMap(dir), new FailingCloseAnalyzerCreator(), new CountingPopulator(), true
		)));
		map.add(new Doc("alpha"));
		assertEquals(1, index.search("text:alpha").size());

		FailingCloseAnalyzerCreator.FAIL_CLOSE.set(true);
		assertFailsWith(FailingCloseAnalyzerCreator.FAILURE, index::close);
		assertDoesNotThrow(() -> openWriter(dir), "the writer must be closed despite the analyzer failure");
	}

	@Test
	void failedCommitOnCloseRebuildsInsteadOfLosingEntities()
	{
		final GigaMap<Doc>     map   = newMap();
		final LuceneIndex<Doc> index = register(map, new FailingDirectoryCreator(this.temp.resolve("lucene")), false);
		map.add(new Doc("alpha"));
		index.commit();
		map.add(new Doc("beta"));
		map.add(new Doc("gamma"));

		FailingDirectoryCreator.FAIL_SYNC.set(true);
		assertFailsWith(FailingDirectoryCreator.SYNC_FAILURE, index::close);

		CountingPopulator.reset();
		assertEquals(List.of("alpha", "beta", "gamma"), texts(index.query("text:alpha OR text:beta OR text:gamma")),
			"the uncommitted entities must not be lost");
		assertEquals(3, CountingPopulator.CALLS.get(), "the index must be rebuilt from the entities");
		index.close();
	}


	///////////////////////////////////////////////////////////////////////////
	// helpers //
	////////////

	private static GigaMap<Doc> newMap()
	{
		final GigaMap<Doc> map = GigaMap.New();
		map.index().bitmap().add(TEXT);
		return map;
	}

	// the part of a storage shutdown that releases the map's indices, with the storage still running
	private static void releaseOnShutdown(final GigaMap<Doc> map)
	{
		((GigaMap.Default<Doc>)map).releaseOnShutdown();
	}

	private static void assertUnusable(final LuceneIndex<Doc> index)
	{
		final Query query = new TermQuery(new Term("text", "alpha"));
		assertFailsWith(UNUSABLE, () -> index.search("text:alpha"));
		assertFailsWith(UNUSABLE, () -> index.search(query));
		assertFailsWith(UNUSABLE, () -> index.search("text:alpha", 10));
		assertFailsWith(UNUSABLE, () -> index.search(query, 0)); // also without results wanted
		assertFailsWith(UNUSABLE, () -> index.query("text:alpha"));
		assertFailsWith(UNUSABLE, () -> index.query("text:alpha", 0));
		assertFailsWith(UNUSABLE, () -> index.query(query, 0));
		assertFailsWith(UNUSABLE, index::commit);
		assertFailsWith(UNUSABLE, () -> index.changeIndexLocation(IndexLocation.Named("x")));
	}

	private static List<String> bitmap(final GigaMap<Doc> map, final String text)
	{
		final List<String> hits = new ArrayList<>();
		map.query(TEXT.is(text)).forEach(d -> hits.add(d.text));
		return hits;
	}


	///////////////////////////////////////////////////////////////////////////
	// fixtures //
	/////////////

	/** MMap directories whose sync or close fails once when armed. */
	static final class FailingDirectoryCreator extends DirectoryCreator
	{
		static final AtomicBoolean FAIL_CLOSE = new AtomicBoolean();
		static final AtomicBoolean FAIL_SYNC  = new AtomicBoolean();
		// fails a flush, after which Lucene closes the writer for good
		static final AtomicBoolean FAIL_OUTPUT = new AtomicBoolean();

		static final String CLOSE_FAILURE  = "close failed";
		static final String SYNC_FAILURE   = "sync failed";
		static final String OUTPUT_FAILURE = "no space left";

		final String path;

		FailingDirectoryCreator(final Path path)
		{
			super();
			this.path = path.toString();
		}

		@Override
		public Directory createDirectory()
		{
			try
			{
				return new FilterDirectory(new MMapDirectory(Path.of(this.path)))
				{
					@Override
					public IndexOutput createOutput(final String name, final IOContext context) throws IOException
					{
						if(FAIL_OUTPUT.getAndSet(false))
						{
							throw new IOException(OUTPUT_FAILURE);
						}
						return super.createOutput(name, context);
					}

					@Override
					public void sync(final Collection<String> names) throws IOException
					{
						if(FAIL_SYNC.getAndSet(false))
						{
							throw new IOException(SYNC_FAILURE);
						}
						super.sync(names);
					}

					@Override
					public void close() throws IOException
					{
						super.close();
						if(FAIL_CLOSE.getAndSet(false))
						{
							throw new IOException(CLOSE_FAILURE);
						}
					}
				};
			}
			catch(final IOException e)
			{
				throw new RuntimeException(e);
			}
		}
	}

	/** Standard analyzers whose close() fails once when armed, after closing. */
	static final class FailingCloseAnalyzerCreator extends AnalyzerCreator
	{
		static final AtomicBoolean FAIL_CLOSE = new AtomicBoolean();
		static final String        FAILURE    = "analyzer close failed";

		static final AtomicReference<Runnable> ON_CLOSE = new AtomicReference<>();

		@Override
		public Analyzer createAnalyzer()
		{
			final Analyzer standard = new StandardAnalyzer();
			return new DelegatingAnalyzerWrapper(Analyzer.PER_FIELD_REUSE_STRATEGY)
			{
				@Override
				protected Analyzer getWrappedAnalyzer(final String fieldName)
				{
					return standard;
				}

				@Override
				public void close()
				{
					standard.close();
					super.close();
					final Runnable onClose = ON_CLOSE.getAndSet(null);
					if(onClose != null)
					{
						onClose.run();
					}
					if(FAIL_CLOSE.getAndSet(false))
					{
						throw new IllegalStateException(FAILURE);
					}
				}
			};
		}
	}

	/** A search blocked in its query rewrite, which runs outside the map's monitor. */
	static final class BlockedSearch
	{
		final CountDownLatch             inSearch = new CountDownLatch(1);
		final CountDownLatch             proceed  = new CountDownLatch(1);
		final AtomicReference<Throwable> failure  = new AtomicReference<>();
		final Thread                     thread   ;

		private BlockedSearch(final LuceneIndex<Doc> index)
		{
			super();
			final Query query = new BlockingQuery(new TermQuery(new Term("text", "alpha")), this.inSearch, this.proceed);
			this.thread = new Thread(() ->
			{
				try
				{
					index.search(query, 10);
				}
				catch(final Throwable t)
				{
					this.failure.set(t);
				}
			});
		}

		static BlockedSearch start(final LuceneIndex<Doc> index) throws InterruptedException
		{
			final BlockedSearch search = new BlockedSearch(index);
			search.thread.start();
			assertTrue(search.inSearch.await(10, TimeUnit.SECONDS), "the search must reach its rewrite");
			return search;
		}

		Throwable finish() throws InterruptedException
		{
			this.proceed.countDown();
			this.thread.join(TimeUnit.SECONDS.toMillis(10));
			assertFalse(this.thread.isAlive(), "the search must finish");
			return this.failure.get();
		}
	}

	static final class BlockingQuery extends Query
	{
		final Query          delegate;
		final CountDownLatch inSearch;
		final CountDownLatch proceed ;

		BlockingQuery(final Query delegate, final CountDownLatch inSearch, final CountDownLatch proceed)
		{
			super();
			this.delegate = delegate;
			this.inSearch = inSearch;
			this.proceed  = proceed ;
		}

		@Override
		public Query rewrite(final IndexSearcher searcher) throws IOException
		{
			this.inSearch.countDown();
			try
			{
				if(!this.proceed.await(10, TimeUnit.SECONDS))
				{
					throw new IOException("not released");
				}
			}
			catch(final InterruptedException e)
			{
				Thread.currentThread().interrupt();
				throw new IOException(e);
			}
			return this.delegate;
		}

		@Override
		public String toString(final String field)
		{
			return "blocking(" + this.delegate.toString(field) + ")";
		}

		@Override
		public void visit(final QueryVisitor visitor)
		{
			this.delegate.visit(visitor);
		}

		@Override
		public boolean equals(final Object obj)
		{
			return obj == this;
		}

		@Override
		public int hashCode()
		{
			return System.identityHashCode(this);
		}
	}

}
