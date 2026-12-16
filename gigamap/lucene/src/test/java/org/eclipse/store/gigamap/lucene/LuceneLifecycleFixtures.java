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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.IndexerString;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoDeletionPolicy;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.function.Executable;

/**
 * Entities, populator and helpers shared by the tests of the Lucene index lifecycle: removal, shutdown,
 * registration on an existing index and the "unstored" commit mark.
 */
final class LuceneLifecycleFixtures
{
	///////////////////////////////////////////////////////////////////////////
	// constants //
	//////////////

	static final String UNSTORED_KEY = "eclipsestore.unstored";


	///////////////////////////////////////////////////////////////////////////
	// static methods //
	///////////////////

	static LuceneIndex<Doc> register(
		final GigaMap<Doc>     map       ,
		final DirectoryCreator creator   ,
		final boolean          autoCommit
	)
	{
		return map.index().register(LuceneIndex.Category(LuceneContext.New(
			creator, AnalyzerCreator.Standard(), new CountingPopulator(), autoCommit
		)));
	}

	static LuceneIndex<Doc> lucene(final GigaMap<Doc> map)
	{
		return map.index().get(LuceneIndex.class);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	static boolean removeLucene(final GigaMap<Doc> map)
	{
		return map.index().remove((Class)LuceneIndex.class);
	}

	/**
	 * Asserts that {@code executable} throws and that the failure, one of its causes or a suppressed failure
	 * carries {@code message}, so that an unrelated failure does not pass.
	 */
	static Throwable assertFailsWith(final String message, final Executable executable)
	{
		final Throwable thrown = assertThrows(Throwable.class, executable);
		if(!carries(thrown, message))
		{
			fail("expected a failure with \"" + message + "\", got " + thrown, thrown);
		}
		return thrown;
	}

	private static boolean carries(final Throwable throwable, final String message)
	{
		if(throwable == null)
		{
			return false;
		}
		if(throwable.getMessage() != null && throwable.getMessage().contains(message))
		{
			return true;
		}
		for(final Throwable suppressed : throwable.getSuppressed())
		{
			if(carries(suppressed, message))
			{
				return true;
			}
		}
		return throwable.getCause() != throwable && carries(throwable.getCause(), message);
	}

	/**
	 * Opens and closes a writer, which needs the directory's write lock. It commits nothing and keeps every
	 * commit point, but like any writer it deletes unreferenced files named like index files.
	 */
	static void openWriter(final Path dir) throws IOException
	{
		try(final FSDirectory directory = FSDirectory.open(dir);
			final IndexWriter writer    = new IndexWriter(directory, new IndexWriterConfig()
				.setIndexDeletionPolicy(NoDeletionPolicy.INSTANCE)
				.setCommitOnClose(false)))
		{
			// nothing to write
		}
	}

	static SegmentInfos latestCommit(final Path dir) throws IOException
	{
		try(final FSDirectory directory = FSDirectory.open(dir))
		{
			return SegmentInfos.readLatestCommit(directory);
		}
	}

	static String unstoredMark(final Path dir) throws IOException
	{
		return latestCommit(dir).getUserData().get(UNSTORED_KEY);
	}

	static long generation(final Path dir) throws IOException
	{
		return latestCommit(dir).getGeneration();
	}

	static List<String> texts(final List<Doc> docs)
	{
		final List<String> texts = new ArrayList<>();
		docs.forEach(d -> texts.add(d.text));
		texts.sort(null);
		return texts;
	}


	///////////////////////////////////////////////////////////////////////////
	// constructors //
	/////////////////

	private LuceneLifecycleFixtures()
	{
		throw new UnsupportedOperationException();
	}


	///////////////////////////////////////////////////////////////////////////
	// fixtures //
	/////////////

	static final class Doc
	{
		String text;

		Doc(final String text)
		{
			super();
			this.text = text;
		}
	}

	static final class TextIndexer extends IndexerString.Abstract<Doc>
	{
		@Override
		protected String getString(final Doc entity)
		{
			return entity.text;
		}
	}

	/**
	 * Counts populated documents, which tells a rebuild, and fails on demand. Static state, because the
	 * populator is part of the stored context and is re-created by a load; reset it after each test.
	 */
	static final class CountingPopulator extends DocumentPopulator<Doc>
	{
		static final String FAILURE = "populate failed";

		static final AtomicInteger CALLS = new AtomicInteger();

		// documents still populated before the failing one; negative while disarmed
		static final AtomicInteger CALLS_BEFORE_FAILURE = new AtomicInteger(-1);
		static final AtomicBoolean ALWAYS_FAIL          = new AtomicBoolean();
		static final AtomicBoolean FAIL_WITH_ERROR      = new AtomicBoolean();

		static void failAfter(final int calls)
		{
			CALLS_BEFORE_FAILURE.set(calls);
		}

		/** The next document fails with an Error instead of an exception. */
		static void failWithError()
		{
			FAIL_WITH_ERROR.set(true);
		}

		static void failAlways()
		{
			ALWAYS_FAIL.set(true);
		}

		static void reset()
		{
			CALLS.set(0);
			CALLS_BEFORE_FAILURE.set(-1);
			ALWAYS_FAIL.set(false);
			FAIL_WITH_ERROR.set(false);
		}

		@Override
		public void populate(final Document document, final Doc entity)
		{
			CALLS.incrementAndGet();
			if(FAIL_WITH_ERROR.getAndSet(false))
			{
				throw new AssertionError(FAILURE);
			}
			if(ALWAYS_FAIL.get() || CALLS_BEFORE_FAILURE.get() >= 0 && CALLS_BEFORE_FAILURE.getAndDecrement() == 0)
			{
				throw new IllegalStateException(FAILURE);
			}
			document.add(createTextField("text", entity.text));
		}
	}

}
