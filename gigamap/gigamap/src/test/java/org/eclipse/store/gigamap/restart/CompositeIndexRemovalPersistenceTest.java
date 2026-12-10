package org.eclipse.store.gigamap.restart;

/*-
 * #%L
 * EclipseStore GigaMap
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.eclipse.store.gigamap.exceptions.UniqueConstraintViolationExceptionBitmap;
import org.eclipse.store.gigamap.types.BinaryCompositeIndexer;
import org.eclipse.store.gigamap.types.CompositeIndexer;
import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.HashingCompositeIndexer;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A removal from a composite bitmap index must be persisted by the next store, also when no other change of
 * that index happened in between. Otherwise the removed entity's key is back in the index after a restart.
 */
public class CompositeIndexRemovalPersistenceTest
{
	static final class Rec
	{
		long a;
		long b;

		Rec(final long a, final long b)
		{
			this.a = a;
			this.b = b;
		}
	}

	static final class BinaryComposite extends BinaryCompositeIndexer.Abstract<Rec>
	{
		@Override
		public String name()
		{
			return "composite";
		}

		@Override
		public long[] index(final Rec entity, final long[] carrier)
		{
			final long[] result = carrier != null && carrier.length >= 2 ? carrier : new long[2];
			result[0] = entity.a;
			result[1] = entity.b;
			return result;
		}
	}

	static final class HashingComposite extends HashingCompositeIndexer.Abstract<Rec>
	{
		@Override
		public String name()
		{
			return "composite";
		}

		@Override
		public Object[] index(final Rec entity, final Object[] carrier)
		{
			final Object[] result = carrier != null && carrier.length >= 2 ? carrier : new Object[2];
			result[0] = entity.a;
			result[1] = entity.b;
			return result;
		}
	}

	@Test
	void binary_removalOnly_uniqueKeyIsFreeAfterRestart(@TempDir final Path dir)
	{
		removalOnly_uniqueKeyIsFreeAfterRestart(dir, new BinaryComposite());
	}

	@Test
	void hashing_removalOnly_uniqueKeyIsFreeAfterRestart(@TempDir final Path dir)
	{
		removalOnly_uniqueKeyIsFreeAfterRestart(dir, new HashingComposite());
	}

	@Test
	void binary_rejectedUpdate_uniqueKeyIsFreeAfterRestart(@TempDir final Path dir)
	{
		rejectedUpdate_uniqueKeyIsFreeAfterRestart(dir, new BinaryComposite());
	}

	@Test
	void hashing_rejectedUpdate_uniqueKeyIsFreeAfterRestart(@TempDir final Path dir)
	{
		rejectedUpdate_uniqueKeyIsFreeAfterRestart(dir, new HashingComposite());
	}

	@Test
	void binary_removalOnly_indexMatchesAfterRestart(@TempDir final Path dir)
	{
		removalOnly_indexMatchesAfterRestart(dir, new BinaryComposite());
	}

	@Test
	void hashing_removalOnly_indexMatchesAfterRestart(@TempDir final Path dir)
	{
		removalOnly_indexMatchesAfterRestart(dir, new HashingComposite());
	}

	@Test
	void binary_removalAfterReload_isPersisted(@TempDir final Path dir)
	{
		removalAfterReload_isPersisted(dir, new BinaryComposite());
	}

	@Test
	void hashing_removalAfterReload_isPersisted(@TempDir final Path dir)
	{
		removalAfterReload_isPersisted(dir, new HashingComposite());
	}

	private static void removalOnly_uniqueKeyIsFreeAfterRestart(
		final Path                     dir      ,
		final CompositeIndexer<Rec, ?> composite
	)
	{
		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().addUniqueConstraints(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			for(int i = 0; i < 100; i++)
			{
				map.add(new Rec(i, 7));
			}
			map.store();

			// only a removal between two stores
			map.removeById(5);
			map.store();
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(99, loaded.size());
			loaded.add(new Rec(5, 7));
			assertEquals(100, loaded.size());
		}
	}

	// an update rejected by a unique constraint removes the entity via its previous state
	private static void rejectedUpdate_uniqueKeyIsFreeAfterRestart(
		final Path                     dir      ,
		final CompositeIndexer<Rec, ?> composite
	)
	{
		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().addUniqueConstraints(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			final Rec first = new Rec(1, 7);
			map.add(first);
			map.add(new Rec(2, 7));
			map.store();

			assertThrows(UniqueConstraintViolationExceptionBitmap.class, () -> map.update(first, r -> r.a = 2));
			assertEquals(1, map.size(), "a rejected update removes the entity");
			map.store();
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(1, loaded.size());
			loaded.add(new Rec(1, 7));
			assertEquals(2, loaded.size());
		}
	}

	private static void removalOnly_indexMatchesAfterRestart(
		final Path                     dir      ,
		final CompositeIndexer<Rec, ?> composite
	)
	{
		final int dataSizeBeforeRestart;
		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().ensure(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			for(int i = 0; i < 100; i++)
			{
				map.add(new Rec(i % 10, 7));
			}
			map.store();

			for(long id = 0; id < 100; id += 2)
			{
				map.removeById(id);
			}
			map.store();
			dataSizeBeforeRestart = dataSize(map);
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(50, loaded.size());
			assertEquals(dataSizeBeforeRestart, dataSize(loaded), "persisted index differs from the stored one");
		}
	}

	// the removals happen on an index that was loaded from the storage
	private static void removalAfterReload_isPersisted(
		final Path                     dir      ,
		final CompositeIndexer<Rec, ?> composite
	)
	{
		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().addUniqueConstraints(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			for(int i = 0; i < 100; i++)
			{
				map.add(new Rec(i, 7));
			}
			map.store();
		}

		final int dataSizeBeforeRestart;
		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			loaded.removeById(5);
			loaded.store();
			loaded.removeById(6);
			loaded.store();
			dataSizeBeforeRestart = dataSize(loaded);
		}

		final GigaMap<Rec> reloaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(reloaded, dir))
		{
			assertEquals(98, reloaded.size());
			assertEquals(dataSizeBeforeRestart, dataSize(reloaded), "persisted index differs from the stored one");
			reloaded.add(new Rec(5, 7));
			reloaded.add(new Rec(6, 7));
			assertEquals(100, reloaded.size());
		}
	}

	private static int dataSize(final GigaMap<Rec> map)
	{
		return map.index().bitmap().createStatistics().entries().get("composite").totalDataMemorySize();
	}
}
