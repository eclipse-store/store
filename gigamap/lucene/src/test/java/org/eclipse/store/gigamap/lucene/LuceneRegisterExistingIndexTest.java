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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.store.gigamap.types.GigaMap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field.Store;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoDeletionPolicy;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.Lock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Registering a {@link LuceneIndex} on a directory that already holds an index with documents fails with an
 * {@link IllegalStateException} before a writer opens on it: the directory is left unchanged, its lock is
 * free and the registration is rolled back. Back-filling on top of the old documents would duplicate every
 * entity, and documents of another map would answer for this map's entity ids. A directory holding an empty
 * index is accepted.
 */
class LuceneRegisterExistingIndexTest
{
	private static final String REJECTED = "already holds a Lucene index with documents";

	@TempDir
	Path temp;

	@AfterEach
	void reset()
	{
		CountingPopulator.reset();
	}


	@Test
	void registrationOnTheDirectoryOfARemovedIndexIsRejected() throws Exception
	{
		final Path             dir     = this.temp.resolve("lucene");
		final GigaMap<Doc>     map     = GigaMap.New();
		final LuceneIndex<Doc> removed = register(map, DirectoryCreator.MMap(dir), true);
		map.add(new Doc("alpha"));
		assertEquals(1, removed.search("text:alpha", 10).size());
		assertTrue(removeLucene(map));

		assertRejected(map, dir);
		assertRejected(map, dir); // a repeated attempt fails the same way

		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(this.temp.resolve("other")), true);
		assertEquals(List.of("alpha"), texts(index.query("text:alpha")),
			"after the rollback the map must accept an index on another directory");
		index.close();
	}

	@Test
	void foreignFilesAndOlderCommitsSurviveTheRejection() throws Exception
	{
		final Path dir = this.temp.resolve("lucene");
		try(final FSDirectory directory = FSDirectory.open(dir);
			final IndexWriter writer    = new IndexWriter(directory,
				new IndexWriterConfig().setIndexDeletionPolicy(NoDeletionPolicy.INSTANCE)))
		{
			final Document document = new Document();
			document.add(new StringField("text", "foreign", Store.YES));
			writer.addDocument(document);
			writer.commit();
			writer.addDocument(document);
			writer.commit();
		}
		// named like an index file, so that any writer opened on the directory deletes it
		Files.writeString(dir.resolve("_zz.si"), "not referenced by any commit");
		assertEquals(2, commitCount(dir));

		final GigaMap<Doc> map = GigaMap.New();
		map.add(new Doc("alpha"));
		// compares the listing, which holds the unreferenced file, before it opens a writer itself
		assertRejected(map, dir);
		assertEquals(2, commitCount(dir), "the older commit point must survive");
	}

	@Test
	void indexWrittenBetweenTheCheckAndTheWriterIsRejected() throws Exception
	{
		final Path         dir = this.temp.resolve("lucene");
		final GigaMap<Doc> map = GigaMap.New();
		map.add(new Doc("alpha"));

		assertFailsWith(REJECTED, () -> register(map, new RacingDirectoryCreator(dir), true));
		assertNull(map.index().get(LuceneIndex.class), "the rejected index must not stay registered");
		try(final FSDirectory     directory = FSDirectory.open(dir);
			final DirectoryReader reader    = DirectoryReader.open(directory))
		{
			assertEquals(1, reader.numDocs(), "only the foreign document");
		}
		assertDoesNotThrow(() -> openWriter(dir), "the write lock must be free");
	}

	@Test
	void anExistingEmptyIndexIsAccepted() throws Exception
	{
		final Path dir = this.temp.resolve("lucene");
		try(final FSDirectory directory = FSDirectory.open(dir);
			final IndexWriter writer    = new IndexWriter(directory, new IndexWriterConfig()))
		{
			writer.commit();
		}
		try(final FSDirectory directory = FSDirectory.open(dir))
		{
			assertTrue(DirectoryReader.indexExists(directory));
		}

		final GigaMap<Doc> map = GigaMap.New();
		map.add(new Doc("alpha"));
		final LuceneIndex<Doc> index = register(map, DirectoryCreator.MMap(dir), true);
		assertEquals(List.of("alpha"), texts(index.query("text:alpha")), "the existing entity must be back-filled");
		index.close();
	}


	///////////////////////////////////////////////////////////////////////////
	// helpers //
	////////////

	private static void assertRejected(final GigaMap<Doc> map, final Path dir) throws IOException
	{
		final String[] before = listing(dir);
		// a directory with documents must be rejected
		assertFailsWith(REJECTED, () -> register(map, DirectoryCreator.MMap(dir), true));
		assertNull(map.index().get(LuceneIndex.class), "the rejected index must not stay registered");
		assertArrayEquals(before, listing(dir), "the directory must be left as it was");
		assertDoesNotThrow(() -> openWriter(dir), "the write lock must be free");
	}

	private static int commitCount(final Path dir) throws IOException
	{
		try(final FSDirectory directory = FSDirectory.open(dir))
		{
			return DirectoryReader.listCommits(directory).size();
		}
	}

	private static String[] listing(final Path dir) throws IOException
	{
		try(final Stream<Path> files = Files.list(dir))
		{
			return files.map(p -> p.getFileName().toString()).sorted().toArray(String[]::new);
		}
	}


	///////////////////////////////////////////////////////////////////////////
	// fixtures //
	/////////////

	/** Another writer commits a document after the registration's check and before its writer takes the lock. */
	static final class RacingDirectoryCreator extends DirectoryCreator
	{
		final Path path;

		RacingDirectoryCreator(final Path path)
		{
			super();
			this.path = path;
		}

		@Override
		public Directory createDirectory()
		{
			try
			{
				return new FilterDirectory(FSDirectory.open(this.path))
				{
					private int locks;

					@Override
					public Lock obtainLock(final String name) throws IOException
					{
						if(++this.locks == 2)
						{
							try(final FSDirectory directory = FSDirectory.open(RacingDirectoryCreator.this.path);
								final IndexWriter writer    = new IndexWriter(directory, new IndexWriterConfig()))
							{
								final Document document = new Document();
								document.add(new StringField("text", "foreign", Store.YES));
								writer.addDocument(document);
							}
						}
						return super.obtainLock(name);
					}
				};
			}
			catch(final IOException e)
			{
				throw new RuntimeException(e);
			}
		}
	}

}
