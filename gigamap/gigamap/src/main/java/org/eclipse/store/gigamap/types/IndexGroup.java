package org.eclipse.store.gigamap.types;

/*-
 * #%L
 * EclipseStore GigaMap
 * %%
 * Copyright (C) 2023 - 2025 MicroStream Software
 * %%
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 * #L%
 */

import org.eclipse.serializer.persistence.types.Storer;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;

/**
 * General typing interface for specialized index category types.
 * 
 * @param <E> the entity type
 */
public interface IndexGroup<E> extends GigaMap.Component<E>
{
	/**
	 * Mutable extension of an {@link IndexGroup}.
	 * 
	 * @param <E> the entity type
	 */
	public interface Internal<E> extends IndexGroup<E>
	{
		/**
		 * Adds an entity with its id to this index.
		 * 
		 * @param entityId the entity's id
		 * @param entity the entity to add
		 */
		public void internalAdd(long entityId, E entity);
		
		/**
		 * Adds entities starting with a certain id to this index.
		 * 
		 * @param firstEntityId the first id which will be incremented for remaining entities
		 * @param entities the entities to add
		 */
		public void internalAddAll(long firstEntityId, Iterable<? extends E> entities);
		
		/**
		 * Adds entities starting with a certain id to this index.
		 *
		 * @param firstEntityId the first id which will be incremented for remaining entities
		 * @param entities the entities to add
		 */
		public default void internalAddAll(final long firstEntityId, final E[] entities)
		{
			this.internalAddAll(firstEntityId, Arrays.asList(entities));
		}
		
		public void internalPrepareIndicesUpdate(E replacedEntity);

		/**
		 * Called under the {@link GigaMap}'s monitor before an add, a remove or a removeAll changes the map, while
		 * the map still shows the state the indices were last aligned with; an in-place update calls
		 * {@link #internalPrepareIndicesUpdate(Object)} at that point instead. A group whose deferred
		 * initialization reads the map, such as a recovery from the entities, completes it here. A throw rejects
		 * the mutation with the map unchanged. Does nothing by default.
		 */
		public default void internalPrepareMutation()
		{
			// nothing to prepare by default
		}

		/**
		 * Called when the {@link GigaMap} is stored, under its monitor, before it registers any changed component
		 * with the storer, so before any entity segment of the store is written. A group that has to fix what its
		 * stored state describes at the start of the store, such as an index whose cache a mutation racing the
		 * rest of the store must not leave looking committed, does it here. Does nothing by default.
		 * 
		 * @param storer the storer of the store
		 */
		public default void internalPrepareStore(final Storer storer)
		{
			// nothing to prepare by default
		}

		/**
		 * Called when this group leaves its {@link GigaMap}: removed from it ({@code removed == true}) or its
		 * storage shut down ({@code removed == false}). Called outside the map's monitor, except for the removal of
		 * a group that {@link #internalIsRemovedUnderMonitor()}, and possibly more than once (concurrent removals, a
		 * removal after a shutdown, a repeated shutdown), so it must be idempotent.
		 * A failing call leaves the group registered.
		 * <p>
		 * The default closes a {@link Closeable} group.
		 *
		 * @param removed whether the group is removed from its map, rather than its storage shut down
		 * @throws IOException if releasing the group's resources fails
		 */
		public default void internalDispose(final boolean removed) throws IOException
		{
			if(this instanceof Closeable)
			{
				((Closeable)this).close();
			}
		}

		/**
		 * Whether a removal disposes and deregisters this group under one hold of the map's monitor, so that no
		 * write or store of the map sees a disposed group that is still registered. Only for a group whose
		 * {@link #internalDispose(boolean)} waits for no thread that may itself wait for the monitor.
		 *
		 * @return {@code false} by default
		 */
		public default boolean internalIsRemovedUnderMonitor()
		{
			return false;
		}

		/**
		 * Updates all affected entries in the indices of this group.
		 *
		 * @param entityId the entity's id
		 * @param replacedEntity old entity
		 * @param entity new entity from which the key will be extracted
		 * @param customConstraints the custom constraints to check, may be {@code null} to check none
		 */
		public void internalUpdateIndices(long entityId, E replacedEntity, E entity, CustomConstraints<? super E> customConstraints);

		/**
		 * De-indexes the entity's previous state, i.e. the state prepared via
		 * {@link #internalPrepareIndicesUpdate(Object)}, without running any user code again.
		 * <p>
		 * The calling context uses this after a failed in-place update whose entity it removes from the
		 * map: the removal re-derives the keys from the entity's mutated state and can therefore not
		 * locate the entries of the entity's previous state. Only the prepared state can, which is why
		 * this must be called before {@link #internalFinishIndicesUpdate()} releases it.
		 * <p>
		 * The default implementation does nothing, which is correct for groups that de-index by entity
		 * id instead of by re-derived keys and hence have no such leftovers.
		 *
		 * @param entityId the entity's id
		 */
		public default void internalRemovePreparedState(final long entityId)
		{
			// no-op by default: groups that de-index by entity id have no state-derived leftovers.
		}

		public void internalFinishIndicesUpdate();
		
		/**
		 * Removes a entity from this index.
		 * 
		 * @param entityId the entity's id
		 * @param entity the entity to remove
		 */
		public void internalRemove(long entityId, E entity);
		
		/**
		 * Removes all entities from this index.
		 */
		public void internalRemoveAll();

		/**
		 * Tries to acquire, <b>without waiting</b>, the locks other than the parent-map monitor that
		 * {@link #internalRemoveAll()} and {@link #internalReindex(GigaMap)} of this group need. Holders of such
		 * a lock may need the monitor to release it (e.g. a vector index's persist or search), so the caller,
		 * which holds the monitor, must never wait for one. On failure nothing is held, and the group keeps new
		 * acquirers of these locks out until {@link #internalUnlockExclusive()} or
		 * {@link #internalCancelExclusive()}, so that a later try succeeds once the current holders are done.
		 * <p>
		 * Called while holding the parent-map monitor. The default needs no locks.
		 *
		 * @return whether all locks are now held by the current thread
		 */
		public default boolean internalTryLockExclusive()
		{
			return true;
		}

		/**
		 * Releases what a successful {@link #internalTryLockExclusive()} acquired and lets new acquirers in again.
		 */
		public default void internalUnlockExclusive()
		{
			// none
		}

		/**
		 * Lets new acquirers in again after unsuccessful {@link #internalTryLockExclusive()} attempts: when the
		 * caller gives up, or waits for something else in between.
		 */
		public default void internalCancelExclusive()
		{
			// none
		}

		/**
		 * Lifecycle hook invoked by {@link GigaIndices.Default#register(IndexCategory)} immediately
		 * after this group has been added, while holding the parent-map lock, to let the group
		 * synchronize itself with entities that already exist in the map at registration time
		 * (back-fill). It is <b>not</b> called on deserialization, so a group that back-fills here
		 * will not re-index everything on restart.
		 * <p>
		 * The default is a no-op. Groups that are registered while the map is still empty (e.g. the
		 * bitmap group at build time) or that back-fill their individual indices when those are added
		 * (e.g. the vector group) do not override it.
		 */
		public default void internalOnRegistered()
		{
			// no-op
		}

		/**
		 * Rebuilds this group's index data from scratch, using the current state of all entities in the
		 * given parent map. Invoked by {@link GigaMap#reindex()} to recover from an index that drifted out
		 * of sync - typically because an indexed entity was mutated directly instead of through
		 * {@link GigaMap#update(long, java.util.function.Consumer)} /
		 * {@link GigaMap#apply(long, java.util.function.Function)}.
		 * <p>
		 * A full rebuild (clear + re-add) rather than a per-entity update replay is required because after a
		 * direct mutation the previous index key is no longer available, so only re-indexing from the
		 * current state is correct.
		 * <p>
		 * The default implementation drops all data via {@link #internalRemoveAll()} and re-adds every
		 * entity via {@link #internalAdd(long, Object)}, which is correct for in-memory groups. Groups with
		 * an external commit cost (e.g. Lucene) should override this to batch the
		 * re-add and commit once.
		 * <p>
		 * The default performs <b>no</b> constraint validation: it is a plain re-add of data that is already
		 * part of the map. A group that backs constraints must override this to re-validate them, because a
		 * rebuild derives every key anew and the current entity state may well violate a constraint that
		 * held when the entities were written (the bitmap group does so for its unique constraints, see
		 * {@code BitmapIndices.Default#internalReindex(GigaMap)}).
		 * <p>
		 * The default is also <b>not failure-atomic</b>: it drops the data before it can know whether the
		 * rebuild succeeds, and {@link #internalAdd(long, Object)} fans out to every index of the group, so
		 * an {@link Indexer} throwing for one entity leaves the entire group holding only the entities
		 * before it - a silently partial state that a subsequent {@code store()} makes durable. A group that
		 * can build its new data aside should override this and swap it in only once complete; the bitmap
		 * group does so per index.
		 *
		 * @param parentMap the map whose entities this group indexes
		 */
		public default void internalReindex(final GigaMap<E> parentMap)
		{
			this.internalRemoveAll();
			parentMap.iterateIndexed((entityId, entity) -> this.internalAdd(entityId, entity));
		}

		public void clearStateChangeMarkers();
	}
	
}
