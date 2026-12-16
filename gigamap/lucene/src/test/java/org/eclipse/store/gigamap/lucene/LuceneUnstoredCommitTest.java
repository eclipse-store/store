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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.serializer.persistence.types.Storer;
import org.eclipse.serializer.persistence.util.Reloader;
import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.IndexGroup;
import org.eclipse.store.gigamap.types.IndexerString;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An index in an external directory holds only what the storage holds. A shutdown rolls back changes that
 * were not stored. A Lucene commit that no storage commit confirmed (eager with autoCommit, an explicit
 * {@link LuceneIndex#commit()}, a store that failed or was never committed, a removal) is marked unstored in
 * the commit user data, and such an index is rebuilt from the entities on its first use after a restart, so
 * a reused entity id never answers for a document the storage never had. A store marks the files stored only
 * after its storage commit succeeded, and only if no later change reached the files.
 */
class LuceneUnstoredCommitTest
{
	@TempDir
	Path temp;

	@AfterEach
	void reset()
	{
		CountingPopulator.reset();
	}


	///////////////////////////////////////////////////////////////////////////
	// after a restart //
	////////////////////

	@Test
	void manualCommitShutdownRollsBackUnstoredChanges() throws Exception
	{
		final long beta = this.firstRun(false, map -> {});
		assertEquals(1, committedDocs(this.luceneDir()), "the shutdown must roll back the unstored beta");
		assertEquals("false", unstoredMark(this.luceneDir()));
		assertEquals(0, this.secondRun(List.of("alpha"), beta), "rolled back files need no rebuild");
	}

	@Test
	void autoCommitUnstoredCommitsAreRebuiltAfterARestart() throws Exception
	{
		final long beta = this.firstRun(true, map -> {});
		assertEquals(2, committedDocs(this.luceneDir()), "precondition: autoCommit committed the unstored beta");
		assertEquals("true", unstoredMark(this.luceneDir()));
		assertEquals(1, this.secondRun(List.of("alpha"), beta), "the index must be rebuilt from the stored alpha");
	}

	@Test
	void explicitCommitBetweenStoresIsRebuiltAfterARestart() throws Exception
	{
		final long beta = this.firstRun(false, map -> lucene(map).commit());
		assertEquals("true", unstoredMark(this.luceneDir()));
		assertEquals(1, this.secondRun(List.of("alpha"), beta), "the index must be rebuilt from the stored alpha");
	}

	@Test
	void cleanCaseNeedsNoRebuildWithManualCommit() throws Exception
	{
		this.assertCleanCaseNeedsNoRebuild(false);
	}

	@Test
	void cleanCaseNeedsNoRebuildWithAutoCommit() throws Exception
	{
		this.assertCleanCaseNeedsNoRebuild(true);
	}

	private void assertCleanCaseNeedsNoRebuild(final boolean autoCommit) throws Exception
	{
		final long beta = this.firstRun(autoCommit, GigaMap::store);
		assertEquals("false", unstoredMark(this.luceneDir()));
		assertEquals(0, this.secondRun(List.of("alpha", "beta"), beta));
	}

	@Test
	void indexWithoutTheMarkIsNotRebuilt() throws Exception
	{
		// files ahead of the storage, as a version without the mark leaves them: beta committed, not stored
		this.firstRun(true, map -> {});
		try(final FSDirectory directory = FSDirectory.open(this.luceneDir());
			final IndexWriter writer    = new IndexWriter(directory, new IndexWriterConfig()))
		{
			writer.setLiveCommitData(Map.<String, String>of().entrySet());
			writer.commit();
		}
		assertNull(unstoredMark(this.luceneDir()));
		assertEquals(2, committedDocs(this.luceneDir()));

		this.withStorage(map ->
		{
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(0, CountingPopulator.CALLS.get(), "a missing mark must count as stored");
		});
	}

	@Test
	void failedLoadRebuildNeverServesTheOldFiles() throws Exception
	{
		this.firstRun(true, map -> {});
		assertEquals("true", unstoredMark(this.luceneDir()));
		this.withStorage(map ->
		{
			CountingPopulator.failAlways();
			assertFailsWith(CountingPopulator.FAILURE, () -> lucene(map).query("text:beta"));
			// the old files must not be served
			assertFailsWith(CountingPopulator.FAILURE, () -> lucene(map).query("text:beta"));
			// a store must not mark the old files stored
			assertFailsWith(CountingPopulator.FAILURE, map::store);
			CountingPopulator.reset();

			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(1, CountingPopulator.CALLS.get(), "the next use must rebuild");
		});
	}

	@Test
	void graphDirectoryNeedsNoRebuildAfterAnExplicitCommitBetweenStores()
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, null, false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			map.add(new Doc("beta"));
			lucene(map).commit();
		}
		this.withStorage(map ->
		{
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(0, CountingPopulator.CALLS.get(), "the graph directory is stored with the map");
		});
	}

	@Test
	void loadRebuildStaysUnstoredUntilTheNextStore() throws Exception
	{
		this.firstRun(true, map -> {});

		this.withStorage(map ->
		{
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(1, CountingPopulator.CALLS.getAndSet(0), "rebuilt");
		});
		assertEquals("true", unstoredMark(this.luceneDir()), "the rebuild alone is not stored");

		this.withStorage(map ->
		{
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(1, CountingPopulator.CALLS.getAndSet(0), "rebuilt again, nothing was stored");
			map.store();
		});
		assertEquals("false", unstoredMark(this.luceneDir()), "a store without changes must mark the files stored");

		this.withStorage(map ->
		{
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(0, CountingPopulator.CALLS.get());
		});
	}

	@Test
	void failedLoadRebuildInsideReindexIsRetried() throws Exception
	{
		final long beta = this.firstRun(true, map -> {});
		assertEquals("true", unstoredMark(this.luceneDir()));

		this.withStorage(map ->
		{
			// the reindex's check pass populates alpha, the load rebuild of its writer fails
			CountingPopulator.failAfter(1);
			assertFailsWith(CountingPopulator.FAILURE, map::reindex);
			CountingPopulator.reset();

			assertEquals(beta, map.add(new Doc("gamma")), "precondition: gamma reuses the id of the unstored beta");
			map.store();
		});
		assertEquals("false", unstoredMark(this.luceneDir()));

		this.withStorage(map ->
		{
			assertEquals(List.of(), texts(lucene(map).query("text:beta")), "the unstored beta must not be served");
			assertEquals(List.of("gamma"), texts(lucene(map).query("text:gamma")));
			assertEquals(0, CountingPopulator.CALLS.get());
		});
	}


	///////////////////////////////////////////////////////////////////////////
	// store phases //
	/////////////////

	@Test
	void eachStoreCommitsOnceAndFlipsOnce() throws Exception
	{
		final Path dir = this.luceneDir();
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			final long afterFirstStore = generation(dir);
			assertEquals("false", unstoredMark(dir));

			map.add(new Doc("beta"));
			map.store();
			assertEquals(afterFirstStore + 2, generation(dir), "one data commit and one flip");
			assertEquals("false", unstoredMark(dir));
			assertEquals(2, committedDocs(dir));

			map.index().bitmap().add(new UpperCaseIndexer());
			map.store();
			assertEquals(afterFirstStore + 2, generation(dir), "a store without Lucene changes must commit nothing");
			map.store();
			assertEquals(afterFirstStore + 2, generation(dir));
		}
	}

	@Test
	void autoCommitEachWriteCommitsUnstoredAndTheStoreFlips() throws Exception
	{
		final Path dir = this.luceneDir();
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(dir), true);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			final long afterFirstStore = generation(dir);
			assertEquals("false", unstoredMark(dir));

			map.add(new Doc("beta"));
			assertEquals(afterFirstStore + 1, generation(dir));
			assertEquals("true", unstoredMark(dir));
			map.store();
			assertEquals(afterFirstStore + 2, generation(dir), "the store must only flip");
			assertEquals("false", unstoredMark(dir));
		}
	}

	@Test
	void storeThatIsNeverCommittedLeavesTheFilesUnstored() throws Exception
	{
		final long beta;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			beta = map.add(new Doc("beta"));

			final Storer storer = manager.createStorer();
			storer.store(map);
			// never committed
		}
		assertEquals(2, committedDocs(this.luceneDir()), "precondition: the first store phase committed beta");
		assertEquals("true", unstoredMark(this.luceneDir()));
		assertEquals(1, this.secondRun(List.of("alpha"), beta), "the index must be rebuilt from the stored alpha");
	}

	@Test
	void onlyTheStoreThatSawTheLastChangesFlips() throws Exception
	{
		final Path dir = this.luceneDir();
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();

			map.add(new Doc("beta"));
			final Storer older = manager.createStorer();
			older.store(map);
			map.add(new Doc("gamma"));
			final Storer newer = manager.createStorer();
			newer.store(map);
			assertEquals("true", unstoredMark(dir));

			older.commit();
			assertEquals("true", unstoredMark(dir), "the older store's state is behind the files");
			newer.commit();
			assertEquals("false", unstoredMark(dir));
		}
	}

	@Test
	void olderStoreCommittingLastIsRebuiltAfterARestart() throws Exception
	{
		this.assertOlderStoreCommittingLastIsRebuilt(true, map -> {});
	}

	@Test
	void olderStoreOfACleanIndexCommittingLastIsRebuiltAfterARestart() throws Exception
	{
		this.assertOlderStoreCommittingLastIsRebuilt(false, map -> {});
	}

	@Test
	void olderStoreCommittingLastMarksAClosedIndex() throws Exception
	{
		this.assertOlderStoreCommittingLastIsRebuilt(true, map -> lucene(map).close());
	}

	@Test
	void olderStoreCommittingLastMarksAnIndexReleasedByTheShutdown() throws Exception
	{
		this.assertOlderStoreCommittingLastIsRebuilt(true, map -> ((GigaMap.Default<Doc>)map).releaseOnShutdown());
	}

	@Test
	void olderStoreCommittingLastMarksAnIndexReleasedByTheShutdownAndRemovedThen() throws Exception
	{
		this.assertOlderStoreCommittingLastIsRebuilt(true, map ->
		{
			((GigaMap.Default<Doc>)map).releaseOnShutdown();
			assertTrue(removeLucene(map));
		});
	}

	@Test
	void reloadingTheIndexKeepsItUnstoredAfterAnOlderStoreCommittedLast() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			storeInReversedOrder(manager, map);

			// the map is not reloaded, so it still holds gamma, which the storage lacks
			Reloader.New(manager.persistenceManager()).reloadFlat(lucene(map));
			map.store();
			assertEquals("true", unstoredMark(this.luceneDir()));
		}
	}

	@Test
	void reloadingTheIndexDiscardsItsOpenWriter() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc>     map   = GigaMap.New();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			final Doc              alpha = new Doc("alpha");
			manager.setRoot(map);
			map.add(alpha);
			manager.storeRoot();

			// stands for an entity the reload changed in the map: the index does not see it
			alpha.text = "beta";
			Reloader.New(manager.persistenceManager()).reloadFlat(index);

			assertEquals(List.of("beta"), texts(index.query("text:alpha OR text:beta")));
			assertEquals(List.of(), texts(index.query("text:alpha")), "the old document must be gone");
			map.store();
			assertEquals("false", unstoredMark(this.luceneDir()), "an ordinary reload does not prevent the mark");
			assertEquals(1, committedDocs(this.luceneDir()));
		}
	}

	@Test
	void reloadingALoadedIndexThatWasOnlySearchedAndClosedRebuildsIt() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
		}

		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc>     map   = manager.root();
			final LuceneIndex<Doc> index = lucene(map);
			final List<Doc>        found = index.query("text:alpha");
			assertEquals(List.of("alpha"), texts(found));
			index.close();

			// stands for an entity the reload changed in the map: the index does not see it
			found.get(0).text = "beta";
			Reloader.New(manager.persistenceManager()).reloadFlat(index);

			assertEquals(List.of(), texts(index.query("text:alpha")), "the old document must be gone");
			assertEquals(List.of("beta"), texts(index.query("text:beta")));
		}
	}

	@Test
	void reloadingALoadedIndexBeforeItsFirstUseRebuildsIt() throws Exception
	{
		final long id;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			id = map.add(new Doc("alpha"));
			manager.storeRoot();
		}

		CountingPopulator.reset();
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc>     map   = manager.root();
			final LuceneIndex<Doc> index = lucene(map);

			// stands for an entity the reload changed in the map: the index does not see it
			map.get(id).text = "beta";
			Reloader.New(manager.persistenceManager()).reloadFlat(index);

			assertEquals(List.of(), texts(index.query("text:alpha")), "the old document must be gone");
			assertEquals(List.of("beta"), texts(index.query("text:beta")));
			assertEquals(1, CountingPopulator.CALLS.get(), "rebuilt once");
		}

		// beta was never stored
		this.withStorage(map -> assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha"))));
	}

	@Test
	void storeFromBeforeAReloadLeavesTheFilesUnstored() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();

			map.add(new Doc("beta"));
			final Storer storer = manager.createStorer();
			storer.store(map);
			Reloader.New(manager.persistenceManager()).reloadFlat(lucene(map));
			assertEquals(List.of("alpha"), texts(lucene(map).query("text:alpha")));
			storer.commit();
			map.store();
			assertEquals("true", unstoredMark(this.luceneDir()), "the storage may hold what the reload dropped");
		}
	}

	@Test
	void reindexAfterAReloadRebuildsOnce() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), true);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			map.add(new Doc("beta"));
			assertEquals("true", unstoredMark(this.luceneDir()), "precondition");

			Reloader.New(manager.persistenceManager()).reloadFlat(lucene(map));
			CountingPopulator.reset();
			map.reindex();
			assertEquals(4, CountingPopulator.CALLS.get(), "each entity once for the check and once for the rebuild");
			assertEquals(List.of("alpha", "beta"), texts(lucene(map).query("text:alpha OR text:beta")));
		}
	}

	@Test
	void searchRunningDuringAReloadSeesTheRebuiltIndex() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc>     map   = GigaMap.New();
			final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			final Doc              alpha = new Doc("alpha");
			manager.setRoot(map);
			map.add(alpha);
			manager.storeRoot();

			final Query query = new ReloadingQuery(new TermQuery(new Term("text", "alpha")), () ->
			{
				alpha.text = "beta";
				Reloader.New(manager.persistenceManager()).reloadFlat(index);
			});
			assertEquals(List.of(), texts(index.query(query)));
		}
	}

	@Test
	void storeRecoversAfterAnErrorThatClosedTheWriter() throws Exception
	{
		final AtomicBoolean failOutput = LuceneRemovalAndShutdownTest.FailingDirectoryCreator.FAIL_OUTPUT;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, new LuceneRemovalAndShutdownTest.FailingDirectoryCreator(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();

			map.add(new Doc("beta"));
			failOutput.set(true);
			assertFailsWith(LuceneRemovalAndShutdownTest.FailingDirectoryCreator.OUTPUT_FAILURE, map::store);

			map.store();
			assertEquals("false", unstoredMark(this.luceneDir()));
		}
		finally
		{
			failOutput.set(false);
		}
		this.withStorage(map ->
		{
			assertEquals(List.of("alpha", "beta"), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(0, CountingPopulator.CALLS.get(), "the files were complete");
		});
	}

	@Test
	void failedUpdateKeepsTheFilesUnstored() throws Exception
	{
		this.storeAfterAFailedUpdate(map -> {});
		assertEquals("true", unstoredMark(this.luceneDir()));
		this.withStorage(map ->
		{
			assertEquals(List.of(), texts(lucene(map).query("text:alpha")));
			assertEquals(List.of("beta"), texts(lucene(map).query("text:beta")));
		});
	}

	@Test
	void reindexAfterAFailedUpdateAllowsTheMarkAgain() throws Exception
	{
		this.storeAfterAFailedUpdate(GigaMap::reindex);
		assertEquals("false", unstoredMark(this.luceneDir()));
		this.withStorage(map ->
		{
			assertEquals(List.of("beta"), texts(lucene(map).query("text:beta")));
			assertEquals(0, CountingPopulator.CALLS.get());
		});
	}

	/** The map does not store an entity whose update failed with an Error, but a rebuild reads it from memory. */
	@Test
	void updateFailedWithAnErrorKeepsTheFilesUnstoredEvenAfterAReindex() throws Exception
	{
		final long id;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			id = map.add(new Doc("alpha"));
			manager.storeRoot();

			CountingPopulator.failWithError();
			assertFailsWith(CountingPopulator.FAILURE, () -> map.update(id, doc -> doc.text = "beta"));
			map.reindex();
			map.store();
			assertEquals("true", unstoredMark(this.luceneDir()));
		}

		this.withStorage(map ->
		{
			final String stored = map.get(id).text;
			assertEquals(List.of(stored), texts(lucene(map).query("text:alpha OR text:beta")));
			assertEquals(List.of(stored), texts(lucene(map).query("text:" + stored)), "found by what the storage holds");
		});
	}

	@Test
	void failedAddIsRolledBackAndDoesNotPreventTheMark() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();

			CountingPopulator.failAfter(0);
			assertFailsWith(CountingPopulator.FAILURE, () -> map.add(new Doc("beta")));
			map.store();
			assertEquals("false", unstoredMark(this.luceneDir()));
		}
	}

	private void storeAfterAFailedUpdate(final Consumer<GigaMap<Doc>> beforeStore)
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			final long alpha = map.add(new Doc("alpha"));
			manager.storeRoot();

			CountingPopulator.failAfter(0);
			assertFailsWith(CountingPopulator.FAILURE, () -> map.update(alpha, d -> d.text = "beta"));
			assertEquals("beta", map.get(alpha).text, "precondition: the map kept the change");
			beforeStore.accept(map);
			map.store();
		}
	}

	@Test
	void failedStoredMarkIsNotWrittenByALaterClose() throws Exception
	{
		final AtomicBoolean failSync = LuceneRemovalAndShutdownTest.FailingDirectoryCreator.FAIL_SYNC;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, new LuceneRemovalAndShutdownTest.FailingDirectoryCreator(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			map.add(new Doc("beta"));
			final Storer storer = manager.createStorer();
			storer.store(map);

			failSync.set(true);
			storer.commit();
			assertFalse(failSync.get(), "precondition: marking the files stored failed");

			lucene(map).close();
			assertEquals("true", unstoredMark(this.luceneDir()));
		}
		finally
		{
			failSync.set(false);
		}
	}

	@Test
	void failedMarkAfterAnOlderStoreIsRetriedByTheNextStore() throws Exception
	{
		final AtomicBoolean failSync = LuceneRemovalAndShutdownTest.FailingDirectoryCreator.FAIL_SYNC;
		final String        failure  = LuceneRemovalAndShutdownTest.FailingDirectoryCreator.SYNC_FAILURE;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, new LuceneRemovalAndShutdownTest.FailingDirectoryCreator(this.luceneDir()), false);
			storeInReversedOrder(manager, map, () -> failSync.set(true));
			assertEquals("false", unstoredMark(this.luceneDir()), "precondition: the mark failed");

			failSync.set(true);
			assertFailsWith(failure, map::store);
			assertEquals("false", unstoredMark(this.luceneDir()), "precondition: the mark failed again");

			map.store();
			assertEquals("true", unstoredMark(this.luceneDir()));
		}
		finally
		{
			failSync.set(false);
		}
	}

	@Test
	void laterStoresDoNotTrustTheFilesAfterAnOlderStoreCommittedLast() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			storeInReversedOrder(manager, map);

			// stores only what changed since the newer store, so the storage still misses gamma
			map.store();
			assertEquals("true", unstoredMark(this.luceneDir()));
		}

		this.withStorage(map ->
		{
			assertEquals(List.of("alpha", "beta"), texts(lucene(map).query("text:alpha OR text:beta OR text:gamma")));
			assertEquals(2, CountingPopulator.CALLS.get(), "the index must be rebuilt");
		});
	}

	private static void storeInReversedOrder(final EmbeddedStorageManager manager, final GigaMap<Doc> map)
	{
		storeInReversedOrder(manager, map, () -> {});
	}

	/**
	 * Stores alpha, then beta and gamma with a storer each, and commits beta's storer last: the storage loses
	 * gamma, the files hold it.
	 */
	private static void storeInReversedOrder(
		final EmbeddedStorageManager manager          ,
		final GigaMap<Doc>           map              ,
		final Runnable               beforeOlderCommit
	)
	{
		manager.setRoot(map);
		map.add(new Doc("alpha"));
		manager.storeRoot();

		map.add(new Doc("beta"));
		final Storer older = manager.createStorer();
		older.store(map);
		map.add(new Doc("gamma"));
		final Storer newer = manager.createStorer();
		newer.store(map);
		newer.commit();
		beforeOlderCommit.run();
		older.commit();
	}

	private void assertOlderStoreCommittingLastIsRebuilt(
		final boolean                olderHasChanges  ,
		final Consumer<GigaMap<Doc>> beforeOlderCommit
	)
		throws Exception
	{
		final Path dir = this.luceneDir();
		final long gamma;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(dir), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();

			if(olderHasChanges)
			{
				map.add(new Doc("beta"));
			}
			final Storer older = manager.createStorer();
			older.store(map);
			gamma = map.add(new Doc("gamma"));
			final Storer newer = manager.createStorer();
			newer.store(map);

			newer.commit();
			assertEquals("false", unstoredMark(dir), "precondition: the newer store marked the files stored");
			beforeOlderCommit.accept(map);
			older.commit();
			assertEquals("true", unstoredMark(dir), "the storage is behind the files again");

		}

		this.withStorage(map ->
		{
			assertEquals(gamma, map.size(), "precondition: the older store won, gamma is lost");
			assertEquals(gamma, map.add(new Doc("delta")), "precondition: delta reuses the id of gamma");
			assertEquals(List.of(), texts(lucene(map).query("text:gamma")), "delta must not answer for gamma");
			assertEquals(List.of("delta"), texts(lucene(map).query("text:delta")));
			map.store();
		});
		assertEquals("false", unstoredMark(dir), "after the rebuild a store marks the files stored again");
	}

	@Test
	void removalBetweenTheStorePhasesLeavesTheFilesUnstored() throws Exception
	{
		final long beta = this.storeAroundAndRestart(map -> assertTrue(removeLucene(map)));
		assertEquals("true", unstoredMark(this.luceneDir()), "a removed index must not be marked stored");
		// the storer stored the map before the removal: the index is still registered after the restart
		assertEquals(2, this.secondRun(List.of("alpha", "beta"), beta), "the index must be rebuilt");
	}

	@Test
	void shutdownReleaseBetweenTheStorePhasesLeavesTheFilesUnstored() throws Exception
	{
		final long beta = this.storeAroundAndRestart(map -> ((GigaMap.Default<Doc>)map).releaseOnShutdown());
		assertEquals("true", unstoredMark(this.luceneDir()), "a released index must not be marked stored");
		// the first store phase committed beta marked unstored, and the released index never flips the mark
		assertEquals(2, this.secondRun(List.of("alpha", "beta"), beta), "the index must be rebuilt");
	}

	@Test
	void rebuildBetweenTheStorePhasesPreventsTheFlip() throws Exception
	{
		final long beta = this.storeAroundAndRestart(GigaMap::reindex);
		assertEquals("true", unstoredMark(this.luceneDir()), "the rebuilt files are not the stored ones");
		assertEquals(2, this.secondRun(List.of("alpha", "beta"), beta), "the index must be rebuilt");
	}

	@Test
	void closeAndReopenWithoutWritesBetweenTheStorePhasesStillFlips() throws Exception
	{
		final long beta = this.storeAroundAndRestart(map ->
		{
			lucene(map).close();
			assertEquals(List.of("alpha", "beta"), texts(lucene(map).query("text:alpha OR text:beta")));
		});
		assertEquals("false", unstoredMark(this.luceneDir()));
		assertEquals(0, this.secondRun(List.of("alpha", "beta"), beta));
	}

	@Test
	void storeAfterCloseMarksStored() throws Exception
	{
		final long beta;
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			beta = map.add(new Doc("beta"));
			lucene(map).close();
			assertEquals("true", unstoredMark(this.luceneDir()), "precondition: close() committed the unstored beta");

			map.store();
			assertEquals("false", unstoredMark(this.luceneDir()), "the store must reopen and mark the files stored");
		}
		assertEquals(0, this.secondRun(List.of("alpha", "beta"), beta));
	}

	@Test
	void storeInsideTheRemovalWindowIsRebuiltAfterARestart() throws Exception
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			assertEquals("false", unstoredMark(this.luceneDir()));

			// the first part of a removal; the deregistration never gets stored
			((IndexGroup.Internal<?>)lucene(map)).internalDispose(true);
			map.add(new Doc("beta")); // ignored by the disposed index
			map.store();              // stores the map with the index still registered
		}
		assertEquals("true", unstoredMark(this.luceneDir()), "the removal must mark the files unstored");

		this.withStorage(map ->
		{
			assertEquals(2, map.size());
			assertEquals(List.of("beta"), texts(lucene(map).query("text:beta")), "the stored beta must be found");
			assertEquals(2, CountingPopulator.CALLS.get(), "the index must be rebuilt");
		});
	}

	@Test
	void storeAfterCloseOfAByteBuffersIndexDoesNotRebuildIt()
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.ByteBuffers(), true);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			map.add(new Doc("beta"));
			manager.storeRoot();
			lucene(map).close();
			CountingPopulator.reset();

			map.store();
			assertEquals(0, CountingPopulator.CALLS.get(), "a store must not reopen an in-memory index");
		}
	}


	///////////////////////////////////////////////////////////////////////////
	// helpers //
	////////////

	private Path storage()
	{
		return this.temp.resolve("storage");
	}

	private Path luceneDir()
	{
		return this.temp.resolve("lucene");
	}

	/**
	 * Stores alpha, adds beta, runs {@code beforeShutdown} and shuts the storage down.
	 *
	 * @return beta's entity id
	 */
	private long firstRun(final boolean autoCommit, final Consumer<GigaMap<Doc>> beforeShutdown)
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), autoCommit);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			final long beta = map.add(new Doc("beta"));
			beforeShutdown.accept(map);
			return beta;
		}
	}

	/**
	 * Restarts, searches first, then adds gamma. If beta was not stored, gamma takes beta's id and must not be
	 * found for beta.
	 *
	 * @return the number of documents the first search populated
	 */
	private int secondRun(final List<String> expected, final long betaId)
	{
		final int[] populated = new int[1];
		this.withStorage(map ->
		{
			assertEquals(expected, texts(lucene(map).query("text:alpha OR text:beta")));
			populated[0] = CountingPopulator.CALLS.get();

			final long gamma = map.add(new Doc("gamma"));
			if(!expected.contains("beta"))
			{
				assertEquals(betaId, gamma, "precondition: gamma reuses the id of the unstored beta");
			}
			assertEquals(expected.contains("beta") ? List.of("beta") : List.of(), texts(lucene(map).query("text:beta")),
				"a reused entity id must not answer for beta");
		});
		return populated[0];
	}

	/**
	 * Stores alpha, adds beta, stores the map with a separate storer, runs {@code betweenPhases} between that
	 * storer's store and commit, and shuts the storage down.
	 *
	 * @return beta's entity id
	 */
	private long storeAroundAndRestart(final Consumer<GigaMap<Doc>> betweenPhases)
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			final GigaMap<Doc> map = GigaMap.New();
			register(map, DirectoryCreator.MMap(this.luceneDir()), false);
			manager.setRoot(map);
			map.add(new Doc("alpha"));
			manager.storeRoot();
			final long beta = map.add(new Doc("beta"));

			final Storer storer = manager.createStorer();
			storer.store(map);
			betweenPhases.accept(map);
			storer.commit();
			return beta;
		}
	}

	private void withStorage(final Consumer<GigaMap<Doc>> logic)
	{
		CountingPopulator.reset();
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(this.storage()))
		{
			logic.accept(manager.root());
		}
	}

	private static int committedDocs(final Path dir) throws IOException
	{
		try(final FSDirectory     directory = FSDirectory.open(dir);
			final DirectoryReader reader    = DirectoryReader.open(directory))
		{
			return reader.numDocs();
		}
	}


	///////////////////////////////////////////////////////////////////////////
	// fixtures //
	/////////////

	/** Runs an action once, while the search runs outside the monitor, and then searches for its delegate. */
	static final class ReloadingQuery extends Query
	{
		private final Query delegate;
		private Runnable    action  ;

		ReloadingQuery(final Query delegate, final Runnable action)
		{
			super();
			this.delegate = delegate;
			this.action   = action  ;
		}

		@Override
		public Query rewrite(final IndexSearcher searcher)
		{
			final Runnable action = this.action;
			this.action = null;
			if(action != null)
			{
				action.run();
			}
			return this.delegate;
		}

		@Override
		public String toString(final String field)
		{
			return this.delegate.toString(field);
		}

		@Override
		public void visit(final QueryVisitor visitor)
		{
			this.delegate.visit(visitor);
		}

		@Override
		public boolean equals(final Object obj)
		{
			return this == obj;
		}

		@Override
		public int hashCode()
		{
			return System.identityHashCode(this);
		}
	}

	static final class UpperCaseIndexer extends IndexerString.Abstract<Doc>
	{
		@Override
		protected String getString(final Doc entity)
		{
			return entity.text.toUpperCase();
		}
	}

}
