package org.eclipse.store.gigamap.types;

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

import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link GigaMap#removeAll()} when an index group fails to clear: the entities are removed anyway, every other
 * group is cleared and persisted, the first failure is thrown, and the ids of the removed entities are not reused,
 * so the stale entries of the failed group find no entity instead of a new one.
 * <p>
 * A stale bitmap entry for a removed entity is invisible to queries while its slot stays empty. The tests make it
 * visible by writing a new entity into that slot with {@link GigaMap#set(long, Object)}.
 */
public class RemoveAllIndexFailureTest
{
	// The stub groups are stored with the map, so their failure mode is controlled from outside.
	static volatile boolean FAIL_A;
	static volatile boolean FAIL_B;
	static volatile boolean FAIL_WITH_ERROR;
	static volatile boolean FAIL_SHARED;

	static final IllegalStateException SHARED_FAILURE = new IllegalStateException("shared removeAll failure");

	@AfterEach
	void disarm()
	{
		FAIL_A          = false;
		FAIL_B          = false;
		FAIL_WITH_ERROR = false;
		FAIL_SHARED     = false;
	}

	static final class InjectedError extends Error
	{
		InjectedError(final String message)
		{
			super(message);
		}
	}

	static final class Item
	{
		final String name;

		Item(final String name)
		{
			this.name = name;
		}
	}

	static final class NameIndexer extends IndexerString.Abstract<Item>
	{
		@Override
		protected String getString(final Item entity)
		{
			return entity.name;
		}
	}

	static final NameIndexer NAME = new NameIndexer();

	/**
	 * An index group that records the ids it holds. Every change replaces the set, so that storing the group
	 * stores its current content: the storer does not store an already stored instance again.
	 */
	static abstract class RecordingGroup implements IndexGroup.Internal<Item>
	{
		final GigaMap<Item> map;
		Set<Long>           ids = new TreeSet<>();

		RecordingGroup(final GigaMap<Item> map)
		{
			this.map = map;
		}

		abstract void checkRemoveAll();

		@Override
		public GigaMap<Item> parentMap()
		{
			return this.map;
		}

		@Override
		public void internalAdd(final long entityId, final Item entity)
		{
			final Set<Long> ids = new TreeSet<>(this.ids);
			ids.add(entityId);
			this.ids = ids;
		}

		@Override
		public void internalAddAll(final long firstEntityId, final Iterable<? extends Item> entities)
		{
			final Set<Long> ids = new TreeSet<>(this.ids);
			long entityId = firstEntityId;
			for(final Item entity : entities)
			{
				ids.add(entityId++);
			}
			this.ids = ids;
		}

		@Override
		public void internalPrepareIndicesUpdate(final Item replacedEntity)
		{
			// nothing to prepare
		}

		@Override
		public void internalUpdateIndices(
			final long                            entityId         ,
			final Item                            replacedEntity   ,
			final Item                            entity           ,
			final CustomConstraints<? super Item> customConstraints
		)
		{
			// the entity keeps its id
		}

		@Override
		public void internalFinishIndicesUpdate()
		{
			// nothing to finish
		}

		@Override
		public void internalRemove(final long entityId, final Item entity)
		{
			final Set<Long> ids = new TreeSet<>(this.ids);
			ids.remove(entityId);
			this.ids = ids;
		}

		@Override
		public void internalRemoveAll()
		{
			this.checkRemoveAll();
			this.ids = new TreeSet<>();
		}

		@Override
		public void clearStateChangeMarkers()
		{
			// stored as a whole with the map
		}
	}

	static final class GroupA extends RecordingGroup
	{
		GroupA(final GigaMap<Item> map)
		{
			super(map);
		}

		@Override
		void checkRemoveAll()
		{
			if(FAIL_SHARED)
			{
				throw SHARED_FAILURE;
			}
			if(FAIL_A)
			{
				throw new IllegalStateException("removeAll failure in GroupA");
			}
		}
	}

	static final class GroupB extends RecordingGroup
	{
		GroupB(final GigaMap<Item> map)
		{
			super(map);
		}

		@Override
		void checkRemoveAll()
		{
			if(FAIL_SHARED)
			{
				throw SHARED_FAILURE;
			}
			if(FAIL_WITH_ERROR)
			{
				throw new InjectedError("removeAll error in GroupB");
			}
			if(FAIL_B)
			{
				throw new IllegalStateException("removeAll failure in GroupB");
			}
		}
	}

	static final class GroupC extends RecordingGroup
	{
		GroupC(final GigaMap<Item> map)
		{
			super(map);
		}

		@Override
		void checkRemoveAll()
		{
			// never fails
		}
	}

	static <G extends RecordingGroup> IndexCategory<Item, G> category(
		final Class<G>                   type   ,
		final Function<GigaMap<Item>, G> factory
	)
	{
		return new IndexCategory<Item, G>()
		{
			@Override
			public Class<? extends G> indexType()
			{
				return type;
			}

			@Override
			public IndexGroup.Internal<Item> createIndexGroup(final GigaMap<Item> gigaMap)
			{
				return factory.apply(gigaMap);
			}
		};
	}

	static GigaMap<Item> newMap()
	{
		final GigaMap<Item> map = GigaMap.New();
		map.index().bitmap().add(NAME);
		map.index().register(category(GroupA.class, GroupA::new));
		map.index().register(category(GroupB.class, GroupB::new));
		map.index().register(category(GroupC.class, GroupC::new));
		return map;
	}

	static void addItems(final GigaMap<Item> map, final int count)
	{
		for(int i = 0; i < count; i++)
		{
			map.add(new Item("item" + i));
		}
	}

	static List<String> names(final GigaMap<Item> map, final String name)
	{
		final List<String> names = new ArrayList<>();
		map.query(NAME.is(name)).forEach(item -> names.add(item.name));
		return names;
	}

	/**
	 * Writes a new entity into the empty slot of the removed "item0" and returns what the bitmap index finds for
	 * "item0": nothing if it was cleared, the new entity if it still holds the stale entry.
	 */
	static List<String> staleBitmapHits(final GigaMap<Item> map)
	{
		map.set(0, new Item("other"));
		return names(map, "item0");
	}

	static Set<Long> ids(final GigaMap<Item> map, final Class<? extends RecordingGroup> type)
	{
		final RecordingGroup group = map.index().get(type);
		return group.ids;
	}

	@Test
	void aFailingGroupDoesNotKeepTheOtherGroupsFromBeingCleared()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 5);
		FAIL_A = true;

		final IllegalStateException failure = assertThrows(IllegalStateException.class, map::removeAll);

		assertEquals("removeAll failure in GroupA", failure.getMessage());
		assertEquals(0, map.size());
		assertEquals(Set.of(0L, 1L, 2L, 3L, 4L), ids(map, GroupA.class), "precondition: GroupA failed to clear");
		assertEquals(Set.of(), ids(map, GroupB.class));
		assertEquals(Set.of(), ids(map, GroupC.class));
		assertEquals(List.of(), staleBitmapHits(map), "the bitmap index must be cleared");
	}

	@Test
	void theIdsOfTheRemovedEntitiesAreNotReusedAfterAFailure()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 5);
		FAIL_A = true;
		assertThrows(IllegalStateException.class, map::removeAll);
		FAIL_A = false;

		assertEquals(5, map.add(new Item("new")));
		for(long entityId = 0; entityId < 5; entityId++)
		{
			assertNull(map.get(entityId), "a stale entry of the failed group must find no entity");
		}
		assertEquals(List.of("new"), names(map, "new"));
	}

	@Test
	void aSuccessfulRemoveAllStartsTheIdsAtZero()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 5);
		FAIL_A = true;
		assertThrows(IllegalStateException.class, map::removeAll);
		FAIL_A = false;

		map.removeAll();

		assertEquals(Set.of(), ids(map, GroupA.class));
		assertEquals(0, map.add(new Item("new")));
	}

	@Test
	void laterFailuresAreAddedAsSuppressed()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 3);
		FAIL_A = true;
		FAIL_B = true;

		final IllegalStateException failure = assertThrows(IllegalStateException.class, map::removeAll);

		assertEquals("removeAll failure in GroupA", failure.getMessage());
		assertEquals(1, failure.getSuppressed().length);
		assertEquals("removeAll failure in GroupB", failure.getSuppressed()[0].getMessage());
		assertEquals(Set.of(), ids(map, GroupC.class));
	}

	@Test
	void theSameFailureFromTwoGroupsIsThrownOnce()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 3);
		FAIL_SHARED = true;

		final IllegalStateException failure = assertThrows(IllegalStateException.class, map::removeAll);

		assertSame(SHARED_FAILURE, failure);
		assertEquals(0, failure.getSuppressed().length, "a failure must not be added to itself");
		assertEquals(Set.of(), ids(map, GroupC.class), "the group after them must be cleared");
	}

	@Test
	void anErrorStopsTheClearingAndKeepsTheEarlierFailure()
	{
		final GigaMap<Item> map = newMap();
		addItems(map, 3);
		FAIL_A          = true;
		FAIL_WITH_ERROR = true;

		final InjectedError error = assertThrows(InjectedError.class, map::removeAll);

		assertEquals(1, error.getSuppressed().length);
		assertEquals("removeAll failure in GroupA", error.getSuppressed()[0].getMessage());
		assertEquals(Set.of(0L, 1L, 2L), ids(map, GroupC.class), "an Error stops the clearing");
		assertEquals(0, map.size());

		FAIL_A          = false;
		FAIL_WITH_ERROR = false;
		assertEquals(3, map.add(new Item("new")), "no id of a removed entity is reused after an Error either");
		assertEquals(List.of(), staleBitmapHits(map), "the bitmap index before the Error must be cleared");
	}

	@Test
	void theClearingOfTheOtherGroupsAndTheKeptIdsArePersisted(@TempDir final Path directory)
	{
		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(newMap(), directory))
		{
			final GigaMap<Item> map = manager.root();
			addItems(map, 5);
			map.store();

			FAIL_A = true;
			assertThrows(IllegalStateException.class, map::removeAll);
			FAIL_A = false;
			map.store();
		}

		try(final EmbeddedStorageManager manager = EmbeddedStorage.start(directory))
		{
			final GigaMap<Item> map = manager.root();
			assertEquals(0, map.size());
			assertEquals(Set.of(), ids(map, GroupB.class), "the clearing of GroupB must be persisted");
			assertEquals(Set.of(), ids(map, GroupC.class), "the clearing of GroupC must be persisted");

			final long entityId = map.add(new Item("new"));
			assertEquals(5, entityId, "the kept ids must be persisted");
			assertEquals(List.of(), staleBitmapHits(map), "the clearing of the bitmap index must be persisted");
		}
	}
}
