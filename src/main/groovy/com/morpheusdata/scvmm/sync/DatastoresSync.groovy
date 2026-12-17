package com.morpheusdata.scvmm.sync

import com.morpheusdata.scvmm.ScvmmApiService
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.core.util.SyncTask
import com.morpheusdata.model.*
import com.morpheusdata.model.projection.DatastoreIdentityProjection
import com.morpheusdata.scvmm.logging.LogInterface
import com.morpheusdata.scvmm.logging.PrefixedLoggerFactory
import groovy.util.logging.Slf4j
import io.reactivex.rxjava3.core.Observable

/**
 * @author rahul.ray
 */

class DatastoresSync {

    /**
     * Marks a datastore record as backed by a Cluster Shared Volume. Provisioning uses this to decide whether a VM
     * can be created as Highly Available.
     */
    static final String EXTERNAL_TYPE_CLUSTERED_SHARED_VOLUME = 'clusteredSharedVolume'
    static final String EXTERNAL_TYPE_HOST_VOLUME = 'hostVolume'

    ComputeServer node
    private Cloud cloud
    private MorpheusContext context
    private ScvmmApiService apiService
    private LogInterface log = PrefixedLoggerFactory.getLogger(DatastoresSync)

    DatastoresSync(ComputeServer node, Cloud cloud, MorpheusContext context) {
        this.node = node
        this.cloud = cloud
        this.context = context
        this.apiService = new ScvmmApiService(context)
    }

    def execute() {
        log.debug "DatastoresSync"
        try {
            List<CloudPool> clusters = context.services.cloud.pool.list(new DataQuery()
                    .withFilter('refType', 'ComputeZone').withFilter('refId', cloud.id)
                    .withFilter('type', 'Cluster').withFilter('internalId', '!=', null))
            StorageVolumeType volumeType = context.services.storageVolume.storageVolumeType.find(new DataQuery().withFilter('code', 'scvmm-datastore'))
            def scvmmOpts = apiService.getScvmmZoneAndHypervisorOpts(context, cloud, node)
            def listResults = apiService.listDatastores(scvmmOpts)
            log.debug("DatastoresSync: listResults: ${listResults}")
            if (listResults.success == true && !listResults.datastores && cloud.regionCode) {
                log.warn("DatastoresSync: the SCVMM Cloud selected for cloud ${cloud.name} has no host storage volumes, so instances " +
                        "can not be given a storage location. Add hosts with storage to the SCVMM Cloud's host groups.")
            }
            if (listResults.success == true && listResults.datastores) {
                List<ComputeServer> existingHosts = context.services.computeServer.list(new DataQuery().withFilter('zone.id', cloud.id)
                        .withFilter('computeServerType.code', 'scvmmHypervisor'))

                // HostSync has already applied the cloud's host group / cluster scope, so only volumes reported by
                // those hosts belong to this cloud. Anything else is storage from an unrelated part of the fabric.
                Set<String> knownHostNames = existingHosts.collect { normalizeHostName(it.hostname) }.findAll { it } as Set
                List<Map> scopedDatastores = listResults.datastores
                if (knownHostNames) {
                    scopedDatastores = listResults.datastores.findAll { data ->
                        def inScope = knownHostNames.contains(normalizeHostName(data.vmHost))
                        if (!inScope) {
                            log.debug("DatastoresSync: skipping volume ${data.name} on host ${data.vmHost} outside of the cloud scope")
                        }
                        inScope
                    }
                } else {
                    log.warn("DatastoresSync: no hypervisor hosts synced for cloud ${cloud.name}, datastores can not be scoped to the cloud")
                }

                def objList = []
                def partitionUniqueIds = []
                scopedDatastores.each { data ->
                    if (!data.partitionUniqueID || !partitionUniqueIds.contains(data.partitionUniqueID)) {
                        objList << data
                    }
                    if (data.partitionUniqueID) {
                        partitionUniqueIds << data.partitionUniqueID
                    }
                }
                log.debug("DatastoresSync: objList: ${objList}")

                // A shared volume is reported once per host that can see it, but only a single record survives the
                // de-duplication above. Keep every reported row per datastore so it can be scoped to every cluster
                // that is able to place VMs on it, and so every reporting host gets its own host volume.
                Map<String, List<Map>> datastoreRecordsByExternalId = [:]
                scopedDatastores.each { data ->
                    datastoreRecordsByExternalId.get(getDataStoreExternalId(data).toString(), []) << data
                }
                Map<String, Set<String>> hostNamesByDatastore = [:]
                datastoreRecordsByExternalId.each { externalId, rows ->
                    Set<String> hostNames = rows.collect { normalizeHostName(it.vmHost) }.findAll { it } as Set
                    if (hostNames) {
                        hostNamesByDatastore[externalId] = hostNames
                    }
                }

                Observable<DatastoreIdentityProjection> existingItems = context.async.cloud.datastore.listIdentityProjections(new DataQuery()
                        .withFilter('category', '=~', 'scvmm.datastore.%').withFilter('refType', 'ComputeZone')
                        .withFilter('refId', cloud.id).withFilter('type', 'generic'))

                SyncTask<DatastoreIdentityProjection, Map, Datastore> syncTask = new SyncTask<>(existingItems, objList as Collection<Map>)
                syncTask.addMatchFunction { existingItem, cloudItem ->
                    existingItem.externalId?.toString() == getDataStoreExternalId(cloudItem)?.toString()
                }.onDelete { removeItems ->
                    removeMissingDatastores(removeItems)
                }.onUpdate { updateItems ->
                    updateMatchedDatastores(updateItems, clusters, existingHosts, volumeType, hostNamesByDatastore, datastoreRecordsByExternalId)
                }.onAdd { itemsToAdd ->
                    addMissingDatastores(itemsToAdd, clusters, existingHosts, volumeType, hostNamesByDatastore, datastoreRecordsByExternalId)
                }.withLoadObjectDetailsFromFinder { List<SyncTask.UpdateItemDto<DatastoreIdentityProjection, Map>> updateItems ->
                    return context.async.cloud.datastore.listById(updateItems.collect { it.existingItem.id } as List<Long>)
                }.start()
            }
        } catch (ex) {
            log.error("DatastoresSync error: {}", ex.getMessage())
        }
    }

    private removeMissingDatastores(List<DatastoreIdentityProjection> removeList) {
        log.debug("removeMissingDatastores: ${cloud} ${removeList.size()}")
        try {
            context.services.cloud.datastore.bulkRemove(removeList)
        } catch (ex) {
            log.error("DatastoresSync: removeMissingDatastores error: {}", ex.getMessage())
        }
    }

    private void updateMatchedDatastores(List<SyncTask.UpdateItem<Datastore, Map>> updateList, clusters, existingHosts, volumeType,
                                         Map<String, Set<String>> hostNamesByDatastore, Map<String, List<Map>> datastoreRecordsByExternalId) {
        try {
            log.debug("updateMatchedDatastores: ${updateList?.size()}")
            updateList.each { item ->
                def masterItem = item.masterItem
                def existingItem = item.existingItem
                def host = findHost(existingHosts, masterItem.vmHost)
                def cluster = findSharedVolumeCluster(masterItem, clusters, host)
                List<CloudPool> owningPools = findOwningPools(masterItem, existingHosts, hostNamesByDatastore, cluster)
                def name = getName(masterItem, cluster, host)
                def externalType = masterItem.isClusteredSharedVolume ? EXTERNAL_TYPE_CLUSTERED_SHARED_VOLUME : EXTERNAL_TYPE_HOST_VOLUME
                def doSave = false

                if (existingItem.online != masterItem.isAvailableForPlacement) {
                    existingItem.online = masterItem.isAvailableForPlacement
                    doSave = true
                }
                if (existingItem.name != name) {
                    existingItem.name = name
                    doSave = true
                }
                def freeSpace = masterItem.freeSpace?.toLong() ?: 0
                if (existingItem.freeSpace != freeSpace) {
                    existingItem.freeSpace = freeSpace
                    doSave = true
                }
                def totalSize = masterItem.size ? masterItem.size?.toLong() : masterItem.capacity ? masterItem.capacity?.toLong() : 0
                if (existingItem.storageSize != totalSize) {
                    existingItem.storageSize = totalSize
                    doSave = true
                }
                if (existingItem.externalType != externalType) {
                    existingItem.externalType = externalType
                    doSave = true
                }
                // Scoping is done entirely through assignedZonePools; a zonePool would hide the datastore whenever
                // no resource pool is selected, since morpheus only returns zonePool=null datastores in that case.
                if (existingItem.zonePool != null) {
                    existingItem.zonePool = null
                    doSave = true
                }
                if (poolIds(existingItem.assignedZonePools) != poolIds(owningPools)) {
                    existingItem.assignedZonePools = owningPools
                    doSave = true
                }
                Datastore datastore = existingItem
                if (doSave) {
                    datastore = context.async.cloud.datastore.save(existingItem).blockingGet() ?: existingItem
                }
                // Host volumes carry per-host size/mount data and may be missing for hosts that joined later, so they
                // are synced every time, independently of whether the datastore record itself changed.
                syncHostVolumes(masterItem, datastore, existingHosts, volumeType, datastoreRecordsByExternalId)
            }
        } catch (e) {
            log.error("Error in updateMatchedDatastores method: ${e}", e)
        }
    }

    private addMissingDatastores(Collection<Map> addList, clusters, existingHosts, volumeType,
                                 Map<String, Set<String>> hostNamesByDatastore, Map<String, List<Map>> datastoreRecordsByExternalId) {
        log.debug("addMissingDatastores: addList?.size(): ${addList?.size()}")
        try {
            addList?.each { Map item ->
                def externalId = getDataStoreExternalId(item)
                ComputeServer host = findHost(existingHosts, item.vmHost)
                def cluster = findSharedVolumeCluster(item, clusters, host)
                List<CloudPool> owningPools = findOwningPools(item, existingHosts, hostNamesByDatastore, cluster)
                def datastoreConfig =
                        [
                                cloud       : cloud,
                                drsEnabled  : false,
                                refId       : cloud.id,
                                type        : 'generic',
                                owner       : cloud.owner,
                                refType     : 'ComputeZone',
                                name        : getName(item, cluster, host),
                                externalId  : externalId,
                                externalType: item.isClusteredSharedVolume ? EXTERNAL_TYPE_CLUSTERED_SHARED_VOLUME : EXTERNAL_TYPE_HOST_VOLUME,
                                online      : item.isAvailableForPlacement,
                                category    : "scvmm.datastore.${cloud.id}",
                                freeSpace   : item.freeSpace?.toLong() ?: 0,
                                active      : cloud.defaultDatastoreSyncActive,
                                storageSize : item.size ? item.size?.toLong() : item.capacity ? item.capacity?.toLong() : 0
                        ]
                log.debug("datastoreConfig: ${datastoreConfig}")
                Datastore datastore = new Datastore(datastoreConfig)
                datastore.assignedZonePools = owningPools
                def savedDataStore = context.async.cloud.datastore.create(datastore).blockingGet()
                log.debug("savedDataStore?.id: ${savedDataStore?.id}")
                if (savedDataStore) {
                    syncHostVolumes(item, savedDataStore, existingHosts, volumeType, datastoreRecordsByExternalId)
                }
            }
        } catch (e) {
            log.error "Error in adding Datastores sync ${e}", e
        }
    }

    /**
     * Creates or updates the host volume on every in-scope host that reported the datastore, mirroring the embedded
     * SCVMM sync which associates each reported row with its host. A host reporting the same datastore twice only
     * gets a single volume.
     */
    private void syncHostVolumes(Map masterItem, Datastore datastore, existingHosts, volumeType, Map<String, List<Map>> datastoreRecordsByExternalId) {
        def externalId = getDataStoreExternalId(masterItem)
        List<Map> rows = datastoreRecordsByExternalId?.get(externalId?.toString()) ?: [masterItem]
        Set<String> syncedHosts = [] as Set
        rows.each { row ->
            ComputeServer rowHost = findHost(existingHosts, row.vmHost)
            if (rowHost && syncedHosts.add(normalizeHostName(rowHost.hostname))) {
                syncVolume(row, rowHost, datastore, volumeType, externalId)
            }
        }
    }

    /**
     * Resolves the cluster that owns a Cluster Shared Volume. Preference is given to the cluster reporting the
     * volume in its shared volume list, falling back to the cluster of the host the volume was discovered on.
     * Volume names are compared exactly; several clusters commonly expose volumes with the same name (e.g.
     * "Volume1"), so the host's cluster is used to disambiguate whenever the host is known.
     */
    private CloudPool findSharedVolumeCluster(Map cloudItem, clusters, ComputeServer host) {
        if (!cloudItem.isClusteredSharedVolume) {
            return null
        }
        def candidates = clusters?.findAll { c -> sharedVolumeNames(c).contains(cloudItem.name?.toString()) } ?: []
        def hostClusterId = host?.resourcePool?.id
        if (hostClusterId) {
            return candidates.find { it.id == hostClusterId } ?: clusters?.find { it.id == hostClusterId } ?: host.resourcePool
        }
        return candidates.size() == 1 ? candidates[0] : null
    }

    /**
     * The shared volume names recorded on the cluster by {@link ClustersSync}. The config value is a list but may
     * have been persisted as its string form, so both shapes are accepted.
     */
    private static Set<String> sharedVolumeNames(CloudPool cluster) {
        def raw = cluster.getConfigProperty('sharedVolumes')
        if (raw == null) {
            return [] as Set
        }
        Collection names
        if (raw instanceof Collection) {
            names = raw
        } else {
            names = raw.toString().replaceAll(/^\[|\]$/, '').split(',').collect { it.trim() }
        }
        return names.findAll { it != null && it.toString() }.collect { it.toString() } as Set
    }

    private static String normalizeHostName(hostName) {
        return hostName ? hostName.toString().trim().toLowerCase() : null
    }

    private static ComputeServer findHost(List<ComputeServer> existingHosts, vmHost) {
        def hostName = normalizeHostName(vmHost)
        return hostName ? existingHosts?.find { normalizeHostName(it.hostname) == hostName } : null
    }

    /**
     * Every cluster able to place a VM on the datastore, derived from the clusters of the hosts that reported it.
     * Datastores are scoped to these pools so that selecting a resource pool during provisioning only offers the
     * storage attached to that cluster. Storage on a host that belongs to no cluster resolves to no pool at all and
     * is dropped by {@code ScvmmCloudProvider.filterDatastores} whenever a cluster is selected.
     */
    private List<CloudPool> findOwningPools(Map cloudItem, List<ComputeServer> existingHosts, Map<String, Set<String>> hostNamesByDatastore, CloudPool sharedVolumeCluster) {
        Set<String> hostNames = hostNamesByDatastore?.get(getDataStoreExternalId(cloudItem)?.toString()) ?: ([normalizeHostName(cloudItem.vmHost)].findAll { it } as Set)
        def owningHosts = existingHosts?.findAll { hostNames.contains(normalizeHostName(it.hostname)) } ?: []
        List<CloudPool> pools = owningHosts.collect { it.resourcePool }.findAll { it }
        if (sharedVolumeCluster) {
            pools = pools + [sharedVolumeCluster]
        }
        return pools.unique { it.id }.collect { new CloudPool(id: it.id) }
    }

    private static Set<Long> poolIds(Collection<CloudPool> pools) {
        return (pools?.collect { it.id }?.findAll { it } ?: []) as Set<Long>
    }

    private syncVolume(item, ComputeServer host, savedDataStore, volumeType, externalId) {
        try {
            // See if the volume is attached to the server yet
            def totalSize = item.size ? item.size?.toLong() : item.capacity ? item.capacity?.toLong() : 0
            def freeSpace = item.freeSpace?.toLong() ?: 0
            def usedSpace = totalSize - freeSpace
            def mountPoint = item.mountPoints?.size() > 0 ? item.mountPoints[0] : null
            StorageVolume existingVolume = host.volumes?.find { it.externalId == externalId?.toString() }
            if (existingVolume) {
                def save = false
                if (existingVolume.internalId != item.id) {
                    existingVolume.internalId = item.id
                    save = true
                }

                if (existingVolume.maxStorage != totalSize) {
                    existingVolume.maxStorage = totalSize
                    save = true
                }

                if (existingVolume.usedStorage != usedSpace) {
                    existingVolume.usedStorage = usedSpace
                    save = true
                }
                if (existingVolume.name != item.name) {
                    existingVolume.name = item.name
                    save = true
                }
                if (existingVolume.volumePath != mountPoint) { // check: volumePath does not exist in StorageVolume
                    existingVolume.volumePath = mountPoint
                    save = true
                }
                if (existingVolume.datastore?.id != savedDataStore.id) {
                    existingVolume.datastore = savedDataStore
                    save = true
                }
                if (save) {
                    context.async.storageVolume.save(existingVolume).blockingGet()
                }
            } else {
                def newVolume = new StorageVolume(
                        type: volumeType,
                        name: item.name,
                        cloudId: cloud?.id,
                        maxStorage: totalSize,
                        usedStorage: usedSpace,
                        externalId: externalId,
                        internalId: item.id,
                        volumePath: mountPoint
                )
                newVolume.datastore = savedDataStore
                context.async.storageVolume.create([newVolume], host).blockingGet()
                log.debug("syncVolume: newVolume created")
            }

        } catch (ex) {
            log.error "Error in volumeSync Datastores ${ex}", ex
        }
    }

    private getDataStoreExternalId(cloudItem) {
        if (cloudItem.partitionUniqueID) {
            return cloudItem.partitionUniqueID
        } else if (cloudItem.isClusteredSharedVolume && cloudItem.storageVolumeID) {
            return cloudItem.storageVolumeID
        } else {
            return "${cloudItem.name}|${cloudItem.vmHost}"
        }
    }

    private getName(ds, cluster, host) {
        def name = ds.name
        if (ds.isClusteredSharedVolume && cluster?.name) {
            name = "${cluster.name} : ${ds.name}"
        } else if (host?.name) {
            name = "${host.name} : ${ds.name}"
        }
        return name
    }
}
