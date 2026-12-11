package com.morpheusdata.scvmm.sync

import com.morpheusdata.scvmm.ScvmmApiService
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataFilter
import com.morpheusdata.core.data.DataOrFilter
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.core.providers.CloudProvider
import com.morpheusdata.core.util.ComputeUtility
import com.morpheusdata.core.util.SyncTask
import com.morpheusdata.model.*
import com.morpheusdata.model.projection.ComputeServerIdentityProjection
import com.morpheusdata.model.projection.StorageVolumeIdentityProjection
import com.morpheusdata.scvmm.logging.LogInterface
import com.morpheusdata.scvmm.logging.PrefixedLoggerFactory
import com.morpheusdata.scvmm.util.MorpheusUtil
import com.morpheusdata.scvmm.util.ScvmmServicePlanUtil
import groovy.util.logging.Slf4j
import io.reactivex.rxjava3.core.Observable

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * @author rahul.ray
 */

class VirtualMachineSync {

    ComputeServer node
    private Cloud cloud
    private MorpheusContext context
    private ScvmmApiService apiService
    private CloudProvider cloudProvider
    private LogInterface log = PrefixedLoggerFactory.getLogger(VirtualMachineSync)

    VirtualMachineSync(ComputeServer node, Cloud cloud, MorpheusContext context, CloudProvider cloudProvider) {
        this.node = node
        this.cloud = cloud
        this.context = context
        this.apiService = new ScvmmApiService(context)
        this.@cloudProvider = cloudProvider
    }

    def execute(createNew) {
        log.debug "VirtualMachineSync"

        try {
            def now = new Date()
            def consoleEnabled = cloud.getConfigProperty('enableVnc') ? true : false
            def scvmmOpts = apiService.getScvmmZoneAndHypervisorOpts(context, cloud, node)

            def listResults = apiService.listVirtualMachines(scvmmOpts)
            log.debug("VM List acquired in ${new Date().time - now.time}ms")

            if (listResults.success == true) {
                def hosts = context.services.computeServer.list(new DataQuery()
                        .withFilter('zone.id', cloud.id)
                        .withFilter('computeServerType.code', 'scvmmHypervisor'))
                Collection<ServicePlan> availablePlans = context.services.servicePlan.list(new DataQuery().withFilters(
                        new DataFilter('active', true),
                        new DataFilter('deleted', '!=', true),
                        new DataFilter('provisionType.code', 'scvmm')
                ))
                ServicePlan fallbackPlan = context.services.servicePlan.find(new DataQuery().withFilter('code', 'internal-custom-scvmm'))
                Collection<ResourcePermission> availablePlanPermissions = []
                if (availablePlans) {
                    availablePlanPermissions = context.services.resourcePermission.list(new DataQuery().withFilters(
                            new DataFilter('morpheusResourceType', 'ServicePlan'),
                            new DataFilter('morpheusResourceId', 'in', availablePlans.collect { pl -> pl.id })
                    ))
                }
                def serverType = context.async.cloud.findComputeServerTypeByCode("scvmmUnmanaged").blockingGet()
                def systemNetworks = context.services.cloud.network.list(
                    new DataQuery().withFilters(
                        new DataOrFilter(
                            new DataFilter('category', '=~', "scvmm.network.${cloud.id}.%"),
                            new DataFilter('category', '=~', "scvmm.vlan.network.${cloud.id}.%")
                        )
                    )
                )?.collectEntries { [(it.externalId): it] } ?: [:]

                def existingVms = context.async.computeServer.listIdentityProjections(new DataQuery()
                        .withFilter('zone.id', cloud.id)
                        .withFilter("computeServerType.code", "!=", 'scvmmHypervisor')
                        .withFilter("computeServerType.code", "!=", 'scvmmController'))

                SyncTask<ComputeServerIdentityProjection, Map, ComputeServer> syncTask = new SyncTask<>(existingVms, listResults.virtualMachines as Collection<Map>)
                syncTask.addMatchFunction { ComputeServerIdentityProjection morpheusItem, Map cloudItem ->
                    morpheusItem.externalId == cloudItem.ID
                }.withLoadObjectDetails { List<SyncTask.UpdateItemDto<ComputeServerIdentityProjection, Map>> updateItems ->
                    Map<Long, SyncTask.UpdateItemDto<ComputeServerIdentityProjection, Map>> updateItemMap = updateItems.collectEntries { [(it.existingItem.id): it] }
                    context.async.computeServer.listById(updateItems?.collect { it.existingItem.id }).map { ComputeServer server ->
                        SyncTask.UpdateItemDto<ComputeServerIdentityProjection, Map> matchItem = updateItemMap[server.id]
                        return new SyncTask.UpdateItem<ComputeServer, Map>(existingItem: server, masterItem: matchItem.masterItem)
                    }
                }.onAdd { itemsToAdd ->
                    if (createNew) {
                        addMissingVirtualMachines(itemsToAdd, availablePlans, fallbackPlan, availablePlanPermissions, hosts, consoleEnabled, serverType, systemNetworks)
                    }
                }.onUpdate { List<SyncTask.UpdateItem<ComputeServer, Map>> updateItems ->
                    updateMatchedVirtualMachines(updateItems, availablePlans, fallbackPlan, hosts, consoleEnabled, serverType, systemNetworks, availablePlanPermissions)
                }.onDelete { List<ComputeServerIdentityProjection> removeItems ->
                    removeMissingVirtualMachines(removeItems)
                }.observe().blockingSubscribe()
            }
        } catch (ex) {
            log.error("cacheVirtualMachines error: ${ex}", ex)
        }
    }

    def addMissingVirtualMachines(List addList, Collection<ServicePlan> availablePlans, ServicePlan fallbackPlan, Collection<ResourcePermission> availablePlanPermissions, List hosts, Boolean consoleEnabled, ComputeServerType defaultServerType, Map systemNetworks) {
         log.debug("addMissingVirtualMachines: ${cloud} ${addList.size()}")
        try {
            for (cloudItem in addList) {
                log.debug "Adding new virtual machine: ${cloudItem.Name}"
                def vmConfig = buildVmConfig(cloudItem, defaultServerType)
                ComputeServer add = new ComputeServer(vmConfig)
                if (cloudItem.Generation != null) {
                    def generation = cloudItem.Generation?.toString() == '2' ? 'generation2' : 'generation1'
                    add.setConfigProperty('generation', generation)
                }
                add.maxStorage = (cloudItem.TotalSize?.toDouble() ?: 0)
                add.usedStorage = (cloudItem.UsedSize?.toDouble() ?: 0)
                add.maxMemory = (cloudItem.Memory?.toLong() ?: 0) * 1024l * 1024l
                add.maxCores = cloudItem.CPUCount.toLong() ?: 1
                add.parentServer = hosts?.find { host -> host.externalId == cloudItem.HostId }
                add.plan = ScvmmServicePlanUtil.findServicePlanBySizing(availablePlans, add.maxMemory, add.maxCores, fallbackPlan, null, cloud.account,
                        availablePlanPermissions, cloudItem.DynamicMemoryEnabled, cloudItem.MemoryAssignedMB,
                        cloudItem.DynamicMemoryMinimumMB, cloudItem.DynamicMemoryMaximumMB)
                if (cloudItem.IpAddress) {
                    add.externalIp = cloudItem.IpAddress
                }
                if (cloudItem.InternalIp) {
                    add.internalIp = cloudItem.InternalIp
                }
                // Operating System
                def osTypeCode = apiService.getMapScvmmOsType(cloudItem.OperatingSystem, true, cloudItem.OperatingSystemWindows?.toString() == 'true' ? 'windows' : null)
                def osTypeCodeStr = osTypeCode ?: 'other'
                def osType = context.services.osType.find(new DataQuery().withFilter('code', osTypeCodeStr))
                if (osType) {
                    add.serverOs = osType
                    add.osType = add.serverOs?.platform?.toString()?.toLowerCase()
                    add.platform = osType?.platform
                }
                add.sshHost = add.internalIp ?: add.externalIp
                if (consoleEnabled) {
                    add.consoleType = 'vmrdp'
                    add.consoleHost = MorpheusUtil.getConsoleHost(add.parentServer)
                    add.consolePort = 2179
                    // Keep DOMAIN\user intact; the console tunnel splits it into RDP username/domain at connect time.
                    // Hypervisor credentials belong on console* only; sshUsername/sshPassword are the guest login.
                    add.consoleUsername = MorpheusUtil.getConsoleUsername(cloud)
                    add.consolePassword = MorpheusUtil.getConsolePassword(cloud)
                }
                add.capacityInfo = new ComputeCapacityInfo(maxCores: add.maxCores, maxMemory: add.maxMemory, maxStorage: add.maxStorage)
                ComputeServer savedServer = context.async.computeServer.create(add).blockingGet()
                if (!savedServer) {
                    log.error "error adding new virtual machine: ${add}"
                } else {
                    syncVolumes(savedServer, cloudItem.Disks)
                    syncInterfaces(savedServer, cloudItem.NetworkAdapters, systemNetworks)
                }
            }
        } catch (ex) {
            log.error("Error in adding VM: ${ex.message}", ex)
        }
    }

    protected updateMatchedVirtualMachines(List<SyncTask.UpdateItem<ComputeServer, Map>> updateList, availablePlans, fallbackPlan,
                                           List<ComputeServer> hosts, consoleEnabled, ComputeServerType defaultServerType, Map systemNetworks,
                                           Collection<ResourcePermission> availablePlanPermissions = []) {
        log.debug("VirtualMachineSync >> updateMatchedVirtualMachines() called")
        try {
            def matchedServers = context.services.computeServer.list(new DataQuery().withFilter('id', 'in', updateList.collect { up -> up.existingItem.id })
                    .withJoins(['account', 'zone', 'computeServerType', 'plan', 'chassis', 'serverOs', 'sourceImage', 'folder', 'createdBy', 'userGroup',
                                'networkDomain', 'interfaces', 'interfaces.addresses', 'controllers', 'snapshots', 'metadata', 'volumes',
                                'volumes.datastore', 'resourcePool', 'parentServer', 'capacityInfo'])).collectEntries { [(it.id): it] }

            List<ComputeServer> saves = []
            Set<Long> interfacesChangedIds = [] as Set
            for (updateMap in updateList) {
                ComputeServer currentServer = matchedServers[updateMap.existingItem.id]
                def masterItem = updateMap.masterItem
                try {
                    log.debug("Checking state of matched SCVMM Server ${masterItem.ID} - ${currentServer}")
                    if (currentServer.status != 'provisioning') {
                        try {
                            Boolean save = false
                            Boolean planInfoChanged = false
                            if (currentServer.name != masterItem.Name) {
                                currentServer.name = masterItem.Name
                                save = true
                            }
                            if (currentServer.internalId != masterItem.VMId) {
                                currentServer.internalId = masterItem.VMId
                                save = true
                            }
                            if (currentServer.computeServerType == null) {
                                currentServer.computeServerType = defaultServerType
                                save = true
                            }
                            if (masterItem.IpAddress && currentServer.externalIp != masterItem.IpAddress) {
                                def netInterface = currentServer.interfaces.find {it.publicIpAddress == currentServer.externalIp}
                                if (netInterface) {
                                    netInterface.publicIpAddress = masterItem.IpAddress
                                    context.async.computeServer.computeServerInterface.save([netInterface]).blockingGet()
                                }
                                if (currentServer.externalIp == currentServer.sshHost) {
                                    currentServer.sshHost = masterItem.IpAddress
                                }
                                currentServer.externalIp = masterItem.IpAddress
                                save = true
                            }
                            if (masterItem.InternalIp && currentServer.internalIp != masterItem.InternalIp) {
                                def netInterface = currentServer.interfaces.find {it.ipAddress == currentServer.internalIp}
                                if (netInterface) {
                                    netInterface.ipAddress = masterItem.InternalIp
                                    context.async.computeServer.computeServerInterface.save([netInterface]).blockingGet()
                                }
                                if (currentServer.internalIp == currentServer.sshHost) {
                                    currentServer.sshHost = masterItem.InternalIp
                                }
                                currentServer.internalIp = masterItem.InternalIp
                                save = true
                            }

                            def maxCores = masterItem.CPUCount.toLong() ?: 1
                            if (currentServer.maxCores != maxCores) {
                                currentServer.maxCores = maxCores
                                planInfoChanged = true
                                save = true
                            }
                            if (currentServer.capacityInfo && currentServer.capacityInfo.maxCores != maxCores) {
                                currentServer.capacityInfo.maxCores = maxCores
                                save = true
                            }
                            def maxMemory = (masterItem.Memory?.toLong() ?: 0) * 1024l * 1024l
                            if (currentServer.maxMemory != maxMemory) {
                                currentServer.maxMemory = maxMemory
                                planInfoChanged = true
                                save = true
                            }

                            // Hot-add capabilities based on VM generation and dynamic memory
                            def hotResize = isTrue(masterItem.DynamicMemoryEnabled)
                            if (masterItem.Generation != null) {
                                def isGen2 = masterItem.Generation?.toString() == '2'
                                def generation = isGen2 ? 'generation2' : 'generation1'
                                if (currentServer.hotResize != hotResize) {
                                    currentServer.hotResize = hotResize
                                    save = true
                                }
                                if (currentServer.cpuHotResize != isGen2) {
                                    currentServer.cpuHotResize = isGen2
                                    save = true
                                }
                                if (currentServer.getConfigProperty('generation') != generation) {
                                    currentServer.setConfigProperty('generation', generation)
                                    save = true
                                }
                            } else if (currentServer.hotResize != hotResize) {
                                currentServer.hotResize = hotResize
                                save = true
                            }
                            def parentServer = hosts?.find { host -> host.externalId == masterItem.HostId }
                            if (parentServer != null && currentServer.parentServer != parentServer) {
                                currentServer.parentServer = parentServer
                                save = true
                            }
                            def consoleType = consoleEnabled ? 'vmrdp' : null
                            def consolePort = consoleEnabled ? 2179 : null
                            def consoleHost = consoleEnabled ? MorpheusUtil.getConsoleHost(currentServer.parentServer) : null
                            // Keep DOMAIN\user intact; the console tunnel splits it into RDP username/domain at connect time.
                            def consoleUsername = MorpheusUtil.getConsoleUsername(cloud)
                            def consolePassword = MorpheusUtil.getConsolePassword(cloud)
                            if (currentServer.consoleType != consoleType) {
                                currentServer.consoleType = consoleType
                                save = true
                            }
                            if (currentServer.consoleHost != consoleHost) {
                                currentServer.consoleHost = consoleHost
                                save = true
                            }
                            if (currentServer.consolePort != consolePort) {
                                currentServer.consolePort = consolePort
                                save = true
                            }
                            if (consoleEnabled) {
                                // Only the console* fields carry the hypervisor account. Never write it to
                                // sshUsername/sshPassword: those are the guest credentials used by agent
                                // install and WinRM, and overwriting them breaks Install/Upgrade Agent.
                                if (consoleUsername != currentServer.consoleUsername) {
                                    currentServer.consoleUsername = consoleUsername
                                    save = true
                                }
                                if (consolePassword != currentServer.consolePassword) {
                                    currentServer.consolePassword = consolePassword
                                    save = true
                                }
                            }
                            // Operating System
                            def osTypeCode = apiService.getMapScvmmOsType(masterItem.OperatingSystem, true, masterItem.OperatingSystemWindows?.toString() == 'true' ? 'windows' : null)
                            def osTypeCodeStr = osTypeCode ?: 'other'
                            def osType = context.services.osType.find(new DataQuery().withFilter('code', osTypeCodeStr))
                            if (osType && currentServer.serverOs != osType) {
                                currentServer.serverOs = osType
                                currentServer.osType = currentServer.serverOs?.platform?.toString()?.toLowerCase()
                                currentServer.platform = osType?.platform
                                planInfoChanged = true
                                save = true
                            }

                            def powerState = masterItem.VirtualMachineState == 'Running' ? ComputeServer.PowerState.on : ComputeServer.PowerState.off
                            if(powerState != currentServer.powerState) {
                                currentServer.powerState = powerState
                                if(currentServer.computeServerType?.guestVm) {
                                    if(currentServer.powerState == ComputeServer.PowerState.on) {
                                        updateWorkloadAndInstanceStatuses(currentServer, Workload.Status.running, 'running')
                                    } else {
                                        def containerStatus = currentServer.powerState == ComputeServer.PowerState.paused ? Workload.Status.suspended : Workload.Status.stopped
                                        def instanceStatus = currentServer.powerState == ComputeServer.PowerState.paused ? 'suspended' : 'stopped'
                                        updateWorkloadAndInstanceStatuses(currentServer, containerStatus, instanceStatus, ['stopping', 'starting'])
                                    }
                                }
                                save = true
                            }

                            //plan
                            ServicePlan plan = ScvmmServicePlanUtil.findServicePlanBySizing(availablePlans, currentServer.maxMemory, currentServer.maxCores,
                                    fallbackPlan, currentServer.plan, currentServer.account, availablePlanPermissions,
                                    masterItem.DynamicMemoryEnabled, masterItem.MemoryAssignedMB,
                                    masterItem.DynamicMemoryMinimumMB, masterItem.DynamicMemoryMaximumMB)
                            if (currentServer.plan?.id != plan?.id) {
                                currentServer.plan = plan
                                planInfoChanged = true
                                save = true
                            }
                            if (masterItem.Disks) {
                                if (currentServer.status != 'resizing' && currentServer.status != 'provisioning') {
                                    if (syncVolumes(currentServer, masterItem.Disks)) {
                                        planInfoChanged = true
                                        save = true
                                    }
                                }
                            }
                            if (planInfoChanged && currentServer.computeServerType?.guestVm) {
                                updateWorkloadAndInstanceSizing(currentServer)
                            }
                            if (masterItem.NetworkAdapters != null) {
                                // Interface changes are persisted by the interface service; no server save needed for them.
                                if (syncInterfaces(currentServer, masterItem.NetworkAdapters, systemNetworks)) {
                                    interfacesChangedIds << currentServer.id
                                }
                            }
                            else {
                                log.debug("Null NetworkAdapters from SCVMM for '${currentServer.name}' (id:${currentServer.id}, externalId:${currentServer.externalId}) - skipping sync")
                            }
                            boolean agentless = currentServer.agentInstalled == false ||
                                    currentServer.powerState in [ComputeServer.PowerState.off, ComputeServer.PowerState.paused]
                            if (agentless && updateVirtualMachineStats(currentServer, masterItem)) {
                                save = true
                            }
                            log.debug ("updateMatchedVirtualMachines: save: ${save}")
                            if (save) {
                                saves << currentServer
                            }
                        } catch (ex) {
                            log.error("Error Updating Virtual Machine ${currentServer?.name} - ${currentServer.externalId} - ${ex}", ex)
                        }
                    }
                } catch (Exception e) {
                    log.error "Error in updating stats: ${e.message}", e
                }
            }
            if (saves) {
                saves = refreshInterfaces(saves, interfacesChangedIds)
            }
            if (saves) {
                context.async.computeServer.bulkSave(saves).blockingGet()
            }
        } catch (Exception e) {
            log.error "Error in updating virtual machines: ${e.message}", e
        }
    }

    /**
     * bulkSave rebinds {@code interfaces} (core orphan-deletes missing rows), so re-read the list for servers whose
     * NICs changed this sync; a server that cannot be re-read is skipped this cycle. Returns the servers to save.
     */
    protected List<ComputeServer> refreshInterfaces(List<ComputeServer> saves, Set<Long> interfacesChangedIds) {
        def stale = saves.findAll { it.id in interfacesChangedIds }
        if (!stale) {
            return saves
        }
        Map<Long, ComputeServer> reloaded = [:]
        try {
            reloaded = context.services.computeServer.list(new DataQuery()
                    .withFilter('id', 'in', stale.collect { it.id })
                    .withJoins(['interfaces', 'interfaces.network', 'interfaces.addresses']))
                    ?.collectEntries { [(it.id): it] } ?: [:]
        } catch (e) {
            log.error("refreshInterfaces: failed to reload interfaces for servers ${stale*.id}: ${e}", e)
        }
        def skipped = []
        stale.each { server ->
            def fresh = reloaded[server.id]
            if (fresh != null) {
                server.interfaces = fresh.interfaces ?: []
            } else {
                skipped << server
            }
        }
        if (skipped) {
            log.warn("refreshInterfaces: not saving servers ${skipped*.id} this cycle; their interfaces could not be reloaded")
        }
        return saves - skipped
    }

    private void updateWorkloadAndInstanceStatuses(ComputeServer server, Workload.Status workloadStatus,
                                                   String instanceStatus, List<String> additionalExcludedStatuses = []) {
        // Update workloads
        context.services.workload.list(new DataQuery().withFilter('server.id', server.id)
                .withFilter('status', '!=', Workload.Status.deploying))?.each { workload ->
            workload.status = workloadStatus
            if (workloadStatus == Workload.Status.running) {
                workload.userStatus = workloadStatus.toString()
            }
            context.services.workload.save(workload)
        }

        // Build excluded statuses list
        def excludedStatuses = [
                'pendingReconfigureApproval',
                'pendingDeleteApproval',
                'removing',
                'restarting',
                'finishing',
                'resizing'
        ]
        if (additionalExcludedStatuses) {
            excludedStatuses.addAll(additionalExcludedStatuses)
        }

        // Update instances
        def instanceIds = context.services.workload.list(new DataQuery()
                .withFilters(
                        new DataFilter('status', '!=', Workload.Status.failed),
                        new DataFilter('status', '!=', Workload.Status.deploying),
                        new DataFilter('instance.status', 'notIn', excludedStatuses),
                        new DataFilter('server.id', server.id)
                ))?.collect { it.instance.id }?.unique()

        if(instanceIds) {
            context.services.instance.list(new DataQuery().withFilter('id', 'in', instanceIds))?.each { instance ->
                instance.status = instanceStatus
                context.services.instance.save(instance)
            }
        }
    }

    /**
     * Pushes a plan/cores/memory/storage change of a discovered VM onto its workloads, and onto each instance whose
     * other workloads already carry the same sizing.
     */
    protected void updateWorkloadAndInstanceSizing(ComputeServer server) {
        try {
            def workloads = context.services.workload.list(new DataQuery().withFilter('server.id', server.id)) ?: []
            workloads.each { Workload workload ->
                workload.plan = server.plan
                workload.maxCores = server.maxCores
                workload.maxMemory = server.maxMemory
                workload.coresPerSocket = server.coresPerSocket
                workload.maxStorage = server.maxStorage
                context.services.workload.save(workload)
            }
            def instanceIds = workloads.collect { it.instance?.id }.findAll { it != null }.unique()
            if (!instanceIds) {
                return
            }
            def instanceWorkloads = context.services.workload.list(new DataQuery().withFilter('instance.id', 'in', instanceIds)) ?: []
            context.services.instance.list(new DataQuery().withFilter('id', 'in', instanceIds))?.each { Instance instance ->
                def sameSizing = instanceWorkloads.findAll { it.instance?.id == instance.id }.every { Workload w ->
                    w.server?.id == server.id || (w.plan?.id == server.plan?.id && w.maxMemory == server.maxMemory &&
                            w.maxCores == server.maxCores && w.coresPerSocket == server.coresPerSocket)
                }
                if (sameSizing) {
                    instance.plan = server.plan
                    instance.maxCores = server.maxCores
                    instance.maxMemory = server.maxMemory
                    instance.maxStorage = server.maxStorage
                    context.services.instance.save(instance)
                }
            }
        } catch (e) {
            log.error("updateWorkloadAndInstanceSizing error for server ${server?.id}: ${e}", e)
        }
    }

    /**
     * Records memory/storage/cpu stats for a VM without an agent (or not running), from the SCVMM listing.
     * Grows maxMemory/maxStorage/usedStorage on the server when SCVMM reports more.
     * @return true when the server itself was modified and needs saving
     */
    protected boolean updateVirtualMachineStats(ComputeServer server, Map vmMap) {
        try {
            Long maxStorage = (vmMap.TotalSize?.toDouble() ?: 0d) as Long
            Long usedStorage = (vmMap.UsedSize?.toDouble() ?: 0d) as Long
            Float cpuPercent = (vmMap.CPUUtilization?.toDouble() ?: 0d) as Float
            Long maxMemory = (vmMap.Memory?.toLong() ?: 0L) * 1024L * 1024L
            Double availablePercent = vmMap.MemoryAvailablePercentage ? vmMap.MemoryAvailablePercentage.toDouble() : 100d
            Long usedMemory = (((100d - availablePercent) / 100d) * maxMemory) as Long
            boolean running = vmMap.VirtualMachineState == 'Running'

            boolean serverChanged = false
            boolean updates = running
            if (maxMemory > (server.maxMemory ?: 0L)) {
                server.maxMemory = maxMemory
                if (server.capacityInfo) {
                    server.capacityInfo.maxMemory = maxMemory
                }
                serverChanged = true
            }
            if (usedMemory != server.capacityInfo?.usedMemory) {
                updates = true
            }
            if (maxStorage > (server.maxStorage ?: 0L)) {
                server.maxStorage = maxStorage
                serverChanged = true
            }
            if (usedStorage > (server.usedStorage ?: 0L)) {
                server.usedStorage = usedStorage
                serverChanged = true
            }
            if (cpuPercent || serverChanged) {
                updates = true
            }
            if (updates) {
                // Saving the server makes core publish another stats row built from capacityInfo and usedCpu, so keep
                // those in step with the SCVMM values published here; otherwise stale values would follow these.
                server.usedCpu = cpuPercent
                if (server.capacityInfo) {
                    server.capacityInfo.maxMemory = maxMemory
                    server.capacityInfo.usedMemory = usedMemory
                    server.capacityInfo.maxStorage = maxStorage
                    server.capacityInfo.usedStorage = usedStorage
                }
                context.async.stats.updateServerStats(server, maxMemory, usedMemory, maxStorage, usedStorage, cpuPercent, running).blockingGet()
                def workload = context.services.workload.find(new DataQuery().withFilter('server.id', server.id))
                if (workload) {
                    context.async.stats.updateWorkloadStats(workload, maxMemory, usedMemory, maxStorage, usedStorage, cpuPercent, running).blockingGet()
                }
            }
            return serverChanged
        } catch (e) {
            log.warn("error updating vm stats for ${server?.id}: ${e}", e)
            return false
        }
    }

    /**
     * Unmanaged discovered VMs are deleted; managed VMs are handed to core as well, which marks them removed from
     * inventory (disableRemovedManagedServer) instead of deleting them. A server of the unmanaged type that has been
     * converted to managed is left alone.
     */
    def removeMissingVirtualMachines(List<ComputeServerIdentityProjection> removeList) {
        log.debug("removeMissingVirtualMachines: ${cloud} ${removeList.size()}")
        if (!removeList) {
            return
        }
        def removeItems = context.services.computeServer.list(new DataQuery()
                .withFilter('id', 'in', removeList.collect { it.id })
                .withJoins(['computeServerType']))?.findAll { ComputeServer server ->
            (server.computeServerType?.code == 'scvmmUnmanaged' && server.managed != true) || server.computeServerType?.managed == true
        } ?: []
        if (removeItems) {
            context.async.computeServer.remove(removeItems).blockingGet()
        }
    }

    private buildVmConfig(Map cloudItem, ComputeServerType defaultServerType) {
        def isGen2 = cloudItem.Generation?.toString() == '2'
        def hasDynamicMemory = isTrue(cloudItem.DynamicMemoryEnabled)
        def vmConfig = [
                name             : cloudItem.Name,
                cloud            : cloud,
                status           : 'provisioned',
                apiKey           : java.util.UUID.randomUUID(),
                account          : cloud.account,
                managed          : false,
                uniqueId         : cloudItem.ID,
                provision        : false,
                hotResize        : hasDynamicMemory,
                cpuHotResize     : isGen2,
                serverType       : 'vm',
                lvmEnabled       : false,
                discovered       : true,
                internalId       : cloudItem.VMId,
                externalId       : cloudItem.ID,
                displayName      : cloudItem.Name,
                singleTenant     : true,
                computeServerType: defaultServerType,
                powerState       : cloudItem.VirtualMachineState == 'Running' ? ComputeServer.PowerState.on : ComputeServer.PowerState.off
        ]
        return vmConfig
    }

    def syncVolumes(server, externalVolumes) {
        log.debug "syncVolumes: ${server}, ${groovy.json.JsonOutput.prettyPrint(externalVolumes?.encodeAsJSON()?.toString())}"

        // Log existing volumes for debugging
        server?.volumes?.each { StorageVolume it ->
            log.debug "Existing Morpheus volume: " +
                    "name=${it.name} (${it.id}), " +
                    "externalId=${it.externalId}, " +
                    "maxStorage=${it.maxStorage}"
        }

        def changes = new AtomicBoolean(false)
        try {
            // SyncTask callbacks run on its scheduler threads, so the running totals are shared atomics.
            def maxStorage = new AtomicLong(0L)

            def existingVolumes = server.volumes
            def masterItems = externalVolumes?.findAll{it != null}

            def existingItems = Observable.fromIterable(existingVolumes)
            def diskNumber = masterItems.size()

            SyncTask<StorageVolumeIdentityProjection, Map, StorageVolume> syncTask = new SyncTask<>(existingItems, masterItems as Collection<Map>)

            syncTask.addMatchFunction { StorageVolumeIdentityProjection storageVolume, Map masterItem ->
                storageVolume.externalId == masterItem.ID
            }.withLoadObjectDetailsFromFinder { List<SyncTask.UpdateItemDto<StorageVolumeIdentityProjection, StorageVolume>> updateItems ->
                context.async.storageVolume.listById(updateItems.collect { it.existingItem.id } as List<Long>)
            }.onAdd { itemsToAdd ->
                maxStorage.addAndGet(addMissingStorageVolumes(itemsToAdd, server, diskNumber))
                if (itemsToAdd) {
                    changes.set(true)
                }
            }.onUpdate { List<SyncTask.UpdateItem<StorageVolume, Map>> updateItems ->
                def result = updateMatchedStorageVolumes(updateItems, server)
                maxStorage.addAndGet(result.maxStorage as Long)
                if (result.changed) {
                    changes.set(true)
                }
            }.onDelete { removeItems ->
                if (removeMissingStorageVolumes(removeItems, server)) {
                    changes.set(true)
                }
            }.start()

            if (server instanceof ComputeServer && server.maxStorage != maxStorage.get()) {
                log.debug "max storage changed for ${server} from ${server.maxStorage} to ${maxStorage.get()}"
                server.maxStorage = maxStorage.get()
                context.async.computeServer.save(server).blockingGet()
                changes.set(true)
            }
        } catch (e) {
            log.error("syncVolumes error: ${e}", e)
        }
        return changes.get()
    }

    /** @return the total size of the volumes created */
    Long addMissingStorageVolumes(itemsToAdd, ComputeServer server, int diskNumber) {
        Long addedStorage = 0L
        def serverVolumeNames = server.volumes.collect{ it.name }
        itemsToAdd?.eachWithIndex { diskData, index ->
            log.debug("adding new volume: ${diskData?.name} (${diskData?.id})")
            def datastore = diskData.datastore ?: loadDatastoreForVolume(diskData.HostVolumeId, diskData.FileShareId, diskData.PartitionUniqueId) ?: null
            def deviceName = diskData.deviceName ?: apiService.getDiskName(diskNumber)
            def volumeName = serverVolumeNames?.getAt(index) ?: getVolumeName(diskData, deviceName, server, index)
            def volumeConfig = [
                    name      : volumeName,
                    size      : diskData.TotalSize?.toLong() ?: 0,
                    rootVolume: diskData.VolumeType == 'BootAndSystem' || !server.volumes?.size(),
                    //deviceName: (diskData.deviceName ?: provisionProvider.getDiskName(diskNumber)),
                    deviceName: deviceName,
                    externalId: diskData.ID,
                    internalId: diskData.Name,
                    storageType: getStorageVolumeType("scvmm-${diskData?.VHDType}-${diskData?.VHDFormat}".toLowerCase()),
            ]
            if (datastore)
                volumeConfig.datastoreId = "${datastore.id}"
            def storageVolume = buildStorageVolume(server.account ?: cloud.account, server, volumeConfig)
            context.services.storageVolume.create(storageVolume)
            server.volumes.add(storageVolume)
            addedStorage += storageVolume.maxStorage ?: 0L
            diskNumber++
            log.debug("added volume: ${storageVolume?.dump()}")
        }
        context.async.computeServer.bulkSave([server]).blockingGet()
        return addedStorage
    }

    /** @return [maxStorage: total size of the matched disks, changed: whether any volume was saved] */
    Map updateMatchedStorageVolumes(updateItems, server) {
        def savedVolumes = []
        Long matchedStorage = 0L
        updateItems?.eachWithIndex { updateMap, index ->
            log.debug("updating volume: ${updateMap.masterItem}")
            StorageVolume volume = updateMap.existingItem
            def masterItem = updateMap.masterItem

            def masterDiskSize = masterItem?.TotalSize?.toLong() ?: 0
            def sizeRange = [min: (volume.maxStorage - ComputeUtility.ONE_GIGABYTE), max: (volume.maxStorage + ComputeUtility.ONE_GIGABYTE)]
            def save = false
            if (masterDiskSize && volume.maxStorage != masterDiskSize && (masterDiskSize <= sizeRange.min || masterDiskSize >= sizeRange.max)) {
                volume.maxStorage = masterDiskSize
                save = true
            }
            if (volume.internalId != masterItem.Name) {
                volume.internalId = masterItem.Name
                save = true
            }
            def isRootVolume = (masterItem?.VolumeType == 'BootAndSystem') || (server.volumes.size() == 1)
            if (volume.rootVolume != isRootVolume) {
                volume.rootVolume = isRootVolume
                save = true
            }
            // Ensure removable is set correctly based on rootVolume status
            def shouldBeRemovable = !isRootVolume
            if (volume.removable != shouldBeRemovable) {
                volume.removable = shouldBeRemovable
                save = true
            }
            if (volume.name == null) {
                volume.name = getVolumeName(masterItem, volume.deviceName, server, index)
                save = true
            }
            if (save) {
                savedVolumes << volume
            }
            matchedStorage += masterDiskSize
        }
        if (savedVolumes.size() > 0) {
            context.async.storageVolume.bulkSave(savedVolumes).blockingGet()
        }
        return [maxStorage: matchedStorage, changed: savedVolumes.size() > 0]
    }

    /** @return true when any volume was removed */
    boolean removeMissingStorageVolumes(removeItems, ComputeServer server) {
        boolean removed = false
        removeItems?.each { currentVolume ->
            log.debug "removing volume: ${currentVolume?.name} (${currentVolume?.id})"
            removed = true
            currentVolume.controller = null
            currentVolume.datastore = null
            server.volumes.remove(currentVolume)
            context.async.computeServer.save(server).blockingGet()
            context.async.storageVolume.remove(currentVolume).blockingGet()
        }
        return removed
    }

    def buildStorageVolume(account, server, volume) {
        def storageVolume = new StorageVolume()
        storageVolume.name = volume.name
        storageVolume.account = account

        storageVolume.maxStorage = volume?.maxStorage?.toLong() ?: volume?.size?.toLong()
        def storageType
        if(volume?.storageType) {
            storageType = context.async.storageVolume.storageVolumeType.get(volume.storageType?.toLong()).blockingGet()
        }
        else {
            storageType = context.async.storageVolume.storageVolumeType.find(new DataQuery().withFilter('code', 'standard')).blockingGet()
        }
        storageVolume.type = storageType

        storageVolume.rootVolume = volume.rootVolume == true
        if (volume.datastoreId) {
            storageVolume.datastoreOption = volume.datastoreId
            storageVolume.datastore = context.services.cloud.datastore.get(storageVolume.datastoreOption.toLong())
            if(storageVolume.datastore) {
                storageVolume.storageServer = storageVolume.datastore.storageServer
            }
            storageVolume.refType = 'Datastore'
            storageVolume.refId = volume.datastoreId?.toLong()
        }

        if (volume.externalId)
            storageVolume.externalId = volume.externalId
        if (volume.internalId)
            storageVolume.internalId = volume.internalId

        if (server instanceof ComputeServer) {
            storageVolume.cloudId = server.cloud?.id
        } else if (server instanceof VirtualImage && server.refType == 'ComputeZone') {
            storageVolume.cloudId = server.refId?.toLong()
        } else if (server instanceof VirtualImageLocation && server.refType == 'ComputeZone') {
            storageVolume.cloudId = server.refId?.toLong()
        }

        storageVolume.deviceName = volume.deviceName

        storageVolume.removable = storageVolume.rootVolume != true
        storageVolume.displayOrder = volume.displayOrder ?: server?.volumes?.size() ?: 0
        return storageVolume
    }

    def loadDatastoreForVolume(hostVolumeId = null, fileShareId = null, partitionUniqueId = null) {
        log.debug "loadDatastoreForVolume: ${hostVolumeId}, ${fileShareId}"
        if (hostVolumeId) {
            StorageVolume storageVolume = context.services.storageVolume.find(new DataQuery().withFilter('internalId', hostVolumeId)
                    .withFilter('datastore.refType', 'ComputeZone').withFilter('datastore.refId', cloud.id))
            def ds = storageVolume?.datastore
            if (!ds && partitionUniqueId) {
                storageVolume = context.services.storageVolume.find(new DataQuery().withFilter('externalId', partitionUniqueId)
                        .withFilter('datastore.refType', 'ComputeZone').withFilter('datastore.refId', cloud.id))
                ds = storageVolume?.datastore
            }
            return ds
        } else if (fileShareId) {
            Datastore datastore = context.services.cloud.datastore.find(new DataQuery()
                    .withFilter('externalId', fileShareId)
                    .withFilter('refType', 'ComputeZone')
                    .withFilter('refId', cloud.id))
            return datastore
        }
        null
    }

    def getStorageVolumeType(String storageVolumeTypeCode) {
        log.debug("getStorageVolumeTypeId - Looking up volumeTypeCode ${storageVolumeTypeCode}")
        def storageVolumeType = context.async.storageVolume.storageVolumeType.find(new DataQuery().withFilter('code', storageVolumeTypeCode ?: 'standard')).blockingGet()
        return storageVolumeType.id
    }

    def getVolumeName(diskData, String deviceName, ComputeServer server, int index) {
        // Check if root volume
        boolean isRootVolume = diskData.VolumeType == 'BootAndSystem' || !server.volumes?.size()
        if (isRootVolume) {
            return 'root'
        } else {
            // Extract disk letter from device name (e.g., 'sdb' -> 'b')
            /*if (deviceName && deviceName.length() > 0) {
                def diskLetter = deviceName[-1]
                if (diskLetter.matches(/[a-z]/)) {
                    // Convert letter to number (a=0, b=1, etc.) and add 1 to start from 1
                    def diskIndex = diskLetter as char
                    def diskNum = (diskIndex - ('a' as char)) + 1
                    return "data-${diskNum}"
                }
            }*/
            return "data-${index}"
        }
    }

    private boolean syncInterfaces(ComputeServer server, List networkAdapters, Map systemNetworks) {
        def changed = false
        try {
            def masterItems = networkAdapters?.findAll { it } ?: []
            def existingInterfaces = server.interfaces?.findAll { it } ?: []
            boolean isPrimaryAssigned = existingInterfaces.any { it.primaryInterface }

            def masterById = masterItems.collectEntries { [(it.ID): it] }
            def existingById = existingInterfaces.findAll { it.externalId }.collectEntries { [(it.externalId): it] }

            // Interfaces created during provisioning may not carry the SCVMM adapter ID yet; adopt them
            // instead of dropping and re-creating them.
            def unmatchedInterfaces = existingInterfaces.findAll { !it.externalId || !masterById.containsKey(it.externalId) }
            def unclaimedAdapters = masterItems.findAll { !existingById.containsKey(it.ID) }
            matchUnclaimedAdapters(unclaimedAdapters, unmatchedInterfaces).each { adapterId, iface ->
                existingById[adapterId] = iface
                unmatchedInterfaces.remove(iface)
            }

            // remove NICs no longer reported by SCVMM
            if (unmatchedInterfaces) {
                def removed = context.async.computeServer.computeServerInterface.remove(unmatchedInterfaces, server).blockingGet()
                if (!removed) {
                    log.warn("syncInterfaces: failed to remove ${unmatchedInterfaces.size()} stale interface(s) from server ${server.id}")
                }
                changed = true
            }

            def usedNames = existingInterfaces.collect { it.name }.findAll { it } as Set
            masterItems.each { masterItem ->
                def existing = existingById[masterItem.ID]
                def network = resolveNetworkForAdapter(masterItem, systemNetworks, existing?.network)
                def isPrimary = getIsPrimary(existing, masterItem, isPrimaryAssigned)
                def dhcp = resolveDhcp(masterItem, existing)
                List<NetAddress> adapterAddresses = buildNetAddresses(masterItem.IPv4Addresses, masterItem.IPv6Addresses)
                Set<String> allIps = adapterAddresses.collect { it.address } as Set
                Boolean active = masterItem.Enabled as Boolean

                if (existing) {
                    def save = false
                    if (existing.externalId != masterItem.ID) { existing.externalId = masterItem.ID; save = true }
                    if (existing.macAddress != masterItem.MacAddress) { existing.macAddress = masterItem.MacAddress; save = true }
                    if (existing.vlanId != masterItem.VLanID?.toString()) { existing.vlanId = masterItem.VLanID?.toString(); save = true }
                    if (existing.network?.id != network?.id) { existing.network = network; save = true }
                    if (existing.dhcp != dhcp) { existing.dhcp = dhcp; save = true }
                    if (existing.primaryInterface != isPrimary) { existing.primaryInterface = isPrimary; save = true }
                    if (active != null && existing.active != active) { existing.active = active; save = true }
                    def existingIps = existing.addresses?.collect { it.address } as Set ?: [] as Set
                    if (existingIps != allIps) {
                        existing.addresses = adapterAddresses
                        save = true
                    }
                    if (save) {
                        context.async.computeServer.computeServerInterface.save([existing]).blockingGet()
                        changed = true
                    }
                } else {
                    def ifaceName = nextInterfaceName(server.sourceImage?.interfaceName, usedNames)
                    usedNames << ifaceName
                    def iface = new ComputeServerInterface(
                        externalId: masterItem.ID,
                        name: ifaceName,
                        macAddress: masterItem.MacAddress,
                        vlanId: masterItem.VLanID?.toString(),
                        network: network,
                        primaryInterface: isPrimary,
                        dhcp: dhcp
                    )
                    if (active != null) {
                        iface.active = active
                    }
                    iface.addresses = adapterAddresses
                    context.async.computeServer.computeServerInterface.create([iface], server).blockingGet()
                    if (isPrimary) isPrimaryAssigned = true
                    changed = true
                }
            }
        } catch (e) {
            log.error("syncInterfaces error: ${e}", e)
        }
        return changed
    }

    /**
     * Pairs SCVMM adapters that have no interface with a matching externalId to existing interfaces that
     * have no (or a stale) externalId. Matching order: shared IP address, MAC address, primary interface for
     * slot 0, then positional (adapter SlotId order against interface displayOrder, preferring the same
     * network). Interfaces created by the appliance during provisioning or reconfigure (e.g. a DHCP NIC with
     * no address yet) would otherwise be dropped and re-created under a duplicate name.
     *
     * @return map of adapter ID to the interface that should adopt it
     */
    static Map<String, ComputeServerInterface> matchUnclaimedAdapters(List unclaimedAdapters, List<ComputeServerInterface> unmatchedInterfaces) {
        Map<String, ComputeServerInterface> matches = [:]
        def remainingIfaces = (unmatchedInterfaces ?: []).findAll { it } as List<ComputeServerInterface>
        def remainingAdapters = (unclaimedAdapters ?: []).findAll { it } as List

        def claim = { masterItem, ComputeServerInterface iface ->
            matches[masterItem.ID?.toString()] = iface
            remainingIfaces.remove(iface)
        }

        remainingAdapters.each { masterItem ->
            def adapterIps = ScvmmApiService.normalizeAddresses(masterItem.IPv4Addresses) + ScvmmApiService.normalizeAddresses(masterItem.IPv6Addresses)
            def match = adapterIps ? remainingIfaces.find { iface ->
                def ifaceIps = ([iface.ipAddress, iface.publicIpAddress] + (iface.addresses?.collect { it.address } ?: [])).findAll { it }.collect { it.toString() }
                ifaceIps.any { adapterIps.contains(it) }
            } : null
            if (match) claim(masterItem, match)
        }
        remainingAdapters = remainingAdapters.findAll { !matches.containsKey(it.ID?.toString()) }

        remainingAdapters.each { masterItem ->
            def mac = normalizeMac(masterItem.MacAddress)
            def match = mac ? remainingIfaces.find { normalizeMac(it.macAddress) == mac } : null
            if (match) claim(masterItem, match)
        }
        remainingAdapters = remainingAdapters.findAll { !matches.containsKey(it.ID?.toString()) }

        remainingAdapters.find { it.SlotId?.toString() == '0' }?.with { masterItem ->
            def match = remainingIfaces.find { it.primaryInterface }
            if (match) claim(masterItem, match)
        }
        remainingAdapters = remainingAdapters.findAll { !matches.containsKey(it.ID?.toString()) }

        def bySlot = remainingAdapters.sort(false) { slotOf(it) }
        def byOrder = remainingIfaces.sort(false) { [(it.primaryInterface ? 0 : 1), it.displayOrder ?: 0, it.id ?: 0] }
        bySlot.each { masterItem ->
            def networkId = masterItem.VirtualNetworkId?.toString()
            def match = byOrder.find { iface ->
                remainingIfaces.contains(iface) && networkId && iface.network?.externalId?.toString() == networkId
            } ?: byOrder.find { remainingIfaces.contains(it) }
            if (match) claim(masterItem, match)
        }
        return matches
    }

    private static Integer slotOf(masterItem) {
        try {
            return masterItem?.SlotId != null ? Integer.parseInt(masterItem.SlotId.toString()) : Integer.MAX_VALUE
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE
        }
    }

    private static String normalizeMac(mac) {
        def value = mac?.toString()?.replaceAll(/[^0-9A-Fa-f]/, '')?.toUpperCase()
        if (!value || value ==~ /0+/) return null
        return value
    }

    /**
     * Picks a name for an interface that SCVMM reports but the appliance has no row for. Uses the image's
     * interface name (default eth0) and increments the trailing index until the name is unused on the server,
     * so a second adapter becomes eth1 rather than a second eth0.
     */
    static String nextInterfaceName(String baseName, Collection<String> usedNames) {
        def base = baseName ?: 'eth0'
        def used = (usedNames ?: []) as Set
        if (!used.contains(base)) return base
        def matcher = base =~ /^(.*?)(\d+)$/
        def prefix = matcher.matches() ? matcher.group(1) : base
        int index = matcher.matches() ? Integer.parseInt(matcher.group(2)) : 0
        String candidate
        do {
            index++
            candidate = "${prefix}${index}".toString()
        } while (used.contains(candidate))
        return candidate
    }

    /**
     * Builds the NetAddress list for an SCVMM adapter from its IPv4/IPv6 address payloads. Payloads may be
     * arrays or, when ConvertTo-Json ran out of depth, whitespace-delimited strings; both are normalized.
     * ipAddress/ipv6Address on ComputeServerInterface are derived from this list, so it is the single source of truth.
     */
    protected static List<NetAddress> buildNetAddresses(def ipv4Addresses, def ipv6Addresses) {
        List<String> ipv4s = ScvmmApiService.normalizeAddresses(ipv4Addresses)
        List<String> ipv6s = ScvmmApiService.normalizeAddresses(ipv6Addresses)
        List<NetAddress> rtn = []
        ipv4s.unique().each { ip -> rtn << new NetAddress(type: NetAddress.AddressType.IPV4, address: ip) }
        ipv6s.unique().findAll { !ipv4s.contains(it) }.each { ip -> rtn << new NetAddress(type: NetAddress.AddressType.IPV6, address: ip) }
        return rtn
    }

    private Network resolveNetworkForAdapter(Map masterItem, Map systemNetworks, Network existingNetwork = null) {
        def vlanSuffix = masterItem.VLanID ? '-' + masterItem.VLanID : ''
        def masterItemNetID = (masterItem.VirtualNetworkId ?: '') + vlanSuffix
        def alternateId = masterItem.ID + vlanSuffix
        def network = existingNetwork ?: systemNetworks[masterItemNetID]
        if (network?.externalId != masterItemNetID && systemNetworks?.get(alternateId)) {
            network = systemNetworks[alternateId]
        }
        // VLAN-tagged adapters on standard VLAN networks: the network is stored under the bare VM network ID
        if (!network && masterItem.VirtualNetworkId) {
            network = systemNetworks?.get(masterItem.VirtualNetworkId)
        }
        return network
    }

    /**
     * IPv6 is always created as Dynamic, so only the IPv4 address type decides DHCP. Static and pool addresses
     * configured inside the guest are reported by SCVMM as Dynamic, so an interface the appliance set up as
     * static or pool-assigned stays non-DHCP.
     */
    static boolean resolveDhcp(Map masterItem, ComputeServerInterface existing) {
        def ipv4Type = masterItem?.IPv4AddressType
        boolean dhcp = ipv4Type ? ipv4Type == 'Dynamic' : masterItem?.IPv6AddressType == 'Dynamic'
        if (dhcp && existing && (existing.poolAssigned || existing.ipMode in ['static', 'pool'])) {
            dhcp = false
        }
        return dhcp
    }

    private boolean getIsPrimary(ComputeServerInterface iface, Map masterItem, boolean isPrimaryAssigned) {
        return (iface?.primaryInterface == true) || (masterItem.SlotId == 0 && !isPrimaryAssigned)
    }

    /**
     * SCVMM reports flags as JSON booleans or 'True'/'False' strings. MorpheusUtils.parseBooleanConfig is not used
     * because it returns true for any Boolean, including false.
     */
    private static boolean isTrue(value) {
        return value == true || value?.toString()?.equalsIgnoreCase('true')
    }

}
