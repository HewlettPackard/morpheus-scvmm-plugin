// Copyright 2026 Hewlett Packard Enterprise Development LP

package com.morpheusdata.scvmm

import com.morpheusdata.PrepareHostResponse
import com.morpheusdata.core.AbstractProvisionProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.core.data.DataAndFilter
import com.morpheusdata.core.data.DataFilter
import com.morpheusdata.core.data.DataOrFilter
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.core.providers.HostProvisionProvider
import com.morpheusdata.core.providers.ProvisionProvider
import com.morpheusdata.core.providers.ResourceProvisionProvider
import com.morpheusdata.core.providers.WorkloadProvisionProvider
import com.morpheusdata.core.util.ComputeUtility
import com.morpheusdata.model.*
import com.morpheusdata.model.provisioning.InstanceRequest
import com.morpheusdata.model.provisioning.HostRequest
import com.morpheusdata.model.provisioning.WorkloadRequest
import com.morpheusdata.request.ResizeRequest
import com.morpheusdata.response.InitializeHypervisorResponse
import com.morpheusdata.response.PrepareCloneInstanceResponse
import com.morpheusdata.response.PrepareInstanceResponse
import com.morpheusdata.response.PrepareWorkloadResponse
import com.morpheusdata.response.ProvisionResponse
import com.morpheusdata.response.ServiceResponse
import com.morpheusdata.scvmm.clone.CloneContext
import com.morpheusdata.scvmm.clone.CloneWizardReconciler
import com.morpheusdata.scvmm.helper.ReconfigurePoolIpHelper
import com.morpheusdata.scvmm.logging.LogInterface
import com.morpheusdata.scvmm.logging.PrefixedLoggerFactory
import com.morpheusdata.scvmm.sync.DatastoresSync
import com.morpheusdata.scvmm.sync.RegisteredStorageFileSharesSync
import com.morpheusdata.scvmm.util.HostMaintenanceMode
import com.morpheusdata.scvmm.util.MorpheusUtil
import groovy.json.JsonSlurper

class ScvmmProvisionProvider extends AbstractProvisionProvider implements WorkloadProvisionProvider, HostProvisionProvider, ResourceProvisionProvider, ProvisionProvider.HypervisorProvisionFacet, HostProvisionProvider.ResizeFacet, WorkloadProvisionProvider.ResizeFacet, ProvisionProvider.BlockDeviceNameFacet, ProvisionProvider.HypervisorConsoleFacet {
    public static final String PROVIDER_CODE = 'scvmm.provision'
    public static final String PROVISION_TYPE_CODE = 'scvmm'
    static final String VMM_CLOUD_DATASTORE_NOT_SUPPORTED = 'Selecting a datastore is not supported when an SCVMM Cloud is selected for this cloud. Choose Auto for storage.'
    public static final diskNames = ['sda', 'sdb', 'sdc', 'sdd', 'sde', 'sdf', 'sdg', 'sdh', 'sdi', 'sdj', 'sdk', 'sdl']

    protected MorpheusContext context
    protected ScvmmPlugin plugin
    ScvmmApiService apiService
    ReconfigurePoolIpHelper poolIpHelper
	private LogInterface log = PrefixedLoggerFactory.getLogger(ScvmmProvisionProvider)

    ScvmmProvisionProvider(ScvmmPlugin plugin, MorpheusContext context) {
        super()
        this.@context = context
        this.@plugin = plugin
        this.apiService = new ScvmmApiService(context)
    }

    protected ReconfigurePoolIpHelper getPoolIpHelper() {
        if (poolIpHelper == null) {
            poolIpHelper = new ReconfigurePoolIpHelper(context, apiService)
        }
        return poolIpHelper
    }

    /**
     * Initialize a compute server as a Hypervisor. Common attributes defined in the {@link InitializeHypervisorResponse} will be used
     * to update attributes on the hypervisor, including capacity information. Additional details can be updated by the plugin provider
     * using the `context.services.computeServer.save(server)` API.
     * @param cloud cloud associated to the hypervisor
     * @param server representing the hypervisor
     * @return a {@link ServiceResponse} containing an {@link InitializeHypervisorResponse}. The response attributes will be
     * used to fill in necessary attributes of the server.
     */
    @Override
    ServiceResponse<InitializeHypervisorResponse> initializeHypervisor(Cloud cloud, ComputeServer server) {
        log.debug("initializeHypervisor: cloud: {}, server: {}", cloud, server)
        ServiceResponse<InitializeHypervisorResponse> rtn = new ServiceResponse<>(new InitializeHypervisorResponse())
        try {
            def sharedController = cloud.getConfigProperty('sharedController')
            if (sharedController) {
                // No controller needed.. we are sharing another cloud's controller
                rtn.success = true
            } else {
                def opts = apiService.getScvmmZoneOpts(context, cloud)
                opts += apiService.getScvmmControllerOpts(cloud, server)
                def serverInfo = apiService.getScvmmServerInfo(opts)
				String versionCode
				versionCode = apiService.extractWindowsServerVersion(serverInfo.osName)
                log.debug("serverInfo: ${serverInfo}")
                if (serverInfo.success == true && serverInfo.hostname) {
                    server.hostname = serverInfo.hostname
                }
                def maxStorage = serverInfo?.disks ? serverInfo?.disks.toLong() : 0L
                def maxMemory = serverInfo?.memory ? serverInfo?.memory.toLong() : 0L
                def maxCores = 1

				// Create proper OS code format
				rtn.data.serverOs = new OsType(code: versionCode)
                rtn.data.commType = 'winrm' //ssh, minrm
                rtn.data.maxMemory = maxMemory
                rtn.data.maxCores = maxCores
                rtn.data.maxStorage = maxStorage
                rtn.success = true
                if (server.agentInstalled != true) {
                    def prepareResults = apiService.prepareNode(opts)
                }
            }
        } catch (e) {
            log.error("initialize hypervisor error:${e}", e)
        }
        return rtn
    }

    /**
     * This method is called before runWorkload and provides an opportunity to perform action or obtain configuration
     * that will be needed in runWorkload. At the end of this method, if deploying a ComputeServer with a VirtualImage,
     * the sourceImage on ComputeServer should be determined and saved.
     * @param workload the Workload object we intend to provision along with some of the associated data needed to determine
     *                 how best to provision the workload
     * @param workloadRequest the RunWorkloadRequest object containing the various configurations that may be needed
     *                        in running the Workload. This will be passed along into runWorkload
     * @param opts additional configuration options that may have been passed during provisioning
     * @return Response from API
     */
    @Override
    ServiceResponse<PrepareWorkloadResponse> prepareWorkload(Workload workload, WorkloadRequest workloadRequest, Map opts) {
        log.debug("prepare workload scvmm")
        ServiceResponse<PrepareWorkloadResponse> resp = new ServiceResponse<PrepareWorkloadResponse>(
                true, // successful
                '', // no message
                null, // no errors
                new PrepareWorkloadResponse(workload: workload) // adding the workload to the response for convenience
        )
        return resp
    }

    /**
     * Some older clouds have a provision type code that is the exact same as the cloud code. This allows one to set it
     * to match and in doing so the provider will be fetched via the cloud providers {@link CloudProvider#getDefaultProvisionTypeCode()} method.
     * @return code for overriding the ProvisionType record code property
     */
    @Override
    String getProvisionTypeCode() {
        return PROVISION_TYPE_CODE
    }

    /**
     * Provide an icon to be displayed for ServicePlans, VM detail page, etc.
     * where a circular icon is displayed
     * @since 0.13.6
     * @return Icon
     */
    @Override
    Icon getCircularIcon() {
        // TODO: change icon paths to correct filenames once added to your project
        return new Icon(path: 'provision-circular.svg', darkPath: 'provision-circular-dark.svg')
    }

    /**
     * Provides a Collection of OptionType inputs that need to be made available to various provisioning Wizards
     * @return Collection of OptionTypes
     */
    @Override
    Collection<OptionType> getOptionTypes() {
        Collection<OptionType> options = []
        options << new OptionType(
                name: 'skip agent install',
                code: 'provisionType.scvmm.noAgent',
                category: 'provisionType.scvmm',
                inputType: OptionType.InputType.CHECKBOX,
                fieldName: 'noAgent',
                fieldContext: 'config',
                fieldCode: 'gomorpheus.optiontype.SkipAgentInstall',
                fieldLabel: 'Skip Agent Install',
                fieldGroup: 'Advanced Options',
                displayOrder: 4,
                required: false,
                enabled: true,
                editable: false,
                global: false,
                placeHolder: null,
                helpBlock: 'Skipping Agent installation will result in a lack of logging and guest operating system statistics. Automation scripts may also be adversely affected.',
                defaultValue: null,
                custom: false,
                fieldClass: null
        )

        options << new OptionType(
                name: 'capability profile',
                code: 'provisionType.scvmm.capabilityProfile',
                category: 'provisionType.scvmm',
                inputType: OptionType.InputType.SELECT,
                fieldName: 'scvmmCapabilityProfile',
                fieldContext: 'config',
                fieldCode: 'gomorpheus.optiontype.CapabilityProfile',
                fieldLabel: 'Capability Profile',
                fieldGroup: 'Options',
                displayOrder: 11,
                required: true,
                enabled: true,
                editable: true,
                global: false,
                defaultValue: null,
                custom: false,
                fieldClass: null,
                optionSource: 'scvmmCapabilityProfile',
                optionSourceType: 'scvmm'
        )

        options << new OptionType(
                code: 'provisionType.scvmm.host',
                inputType: OptionType.InputType.SELECT,
                name: 'host',
                category: 'provisionType.scvmm',
                optionSourceType: 'scvmm',
                fieldName: 'hostId',
                fieldCode: 'gomorpheus.optiontype.Host',
                fieldLabel: 'Host',
                fieldContext: 'config',
                fieldGroup: 'Options',
                required: false,
                enabled: true,
                optionSource: 'scvmmHost',
                editable: false,
                global: false,
                defaultValue: null,
                custom: false,
                displayOrder: 102,
                fieldClass: null
        )

        return options
    }

    /**
     * Provides a Collection of OptionType inputs for configuring node types
     * @since 0.9.0
     * @return Collection of OptionTypes
     */
    @Override
    Collection<OptionType> getNodeOptionTypes() {
        Collection<OptionType> nodeOptions = []
        nodeOptions << new OptionType(
                name: 'virtual image type',
                code: 'scvmm-node-virtual-image-type',
                category:'provisionType.scvmm.custom',
                fieldContext: 'config',
                fieldName: 'virtualImageSelect',
                fieldCode: null,
                fieldLabel: null,
                fieldGroup: null,
                inputType: OptionType.InputType.RADIO,
                displayOrder:9,
                fieldClass:'inline',
                required: false,
                editable: true,
                optionSource: 'virtualImageTypeList'
        )

        nodeOptions << new OptionType(
                code: 'scvmm-node-image',
                inputType: OptionType.InputType.SELECT,
                name: 'virtual image',
                optionSourceType: 'scvmm',
                optionSource: 'scvmmVirtualImages',
                fieldName: 'virtualImage.id',
                fieldCode: 'gomorpheus.label.vmImage',
                fieldLabel: 'VM Image',
                fieldContext: 'domain',
                category:'provisionType.scvmm.custom',
                noSelection: 'Select',
                required: false,
                enabled: true,
                editable: true,
                global: false,
                defaultValue: null,
                custom: false,
                displayOrder: 10,
                fieldClass: null,
                visibleOnCode: 'config.virtualImageSelect:vi',
        )

        nodeOptions << new OptionType(
                name: 'osType',
                code: 'scvmm-node-os-type',
                fieldContext: 'domain',
                fieldName: 'osType.id',
                fieldCode: 'gomorpheus.optiontype.OsType',
                fieldLabel: 'OsType',
                inputType: OptionType.InputType.SELECT,
                displayOrder:11,
                fieldClass:null,
                required: false,
                editable: true,
                noSelection: 'Select',
                global: false,
                category:'provisionType.scvmm.custom',
                optionSource: 'osTypes',
                visibleOnCode: 'config.virtualImageSelect:os'
        )

        nodeOptions << new OptionType(
                name: 'log folder',
                code: 'scvmm-node-log-folder',
                fieldContext: 'domain',
                fieldName: 'mountLogs',
                fieldCode: 'gomorpheus.optiontype.LogFolder',
                fieldLabel: 'Log Folder',
                fieldGroup: null,
                inputType: OptionType.InputType.TEXT,
                displayOrder: 20,
                category:'provisionType.scvmm.custom',
                required: false,
                enabled:true,
                editable: true,
                global:false,
                placeHolder:null,
                defaultValue:null,
                custom:false,
                fieldClass:null
        )
        nodeOptions << new OptionType(
                name: 'config folder',
                code: 'scvmm-node-config-folder',
                fieldContext: 'domain',
                fieldName: 'mountConfig',
                fieldCode: 'gomorpheus.optiontype.ConfigFolder',
                fieldLabel: 'Config Folder',
                fieldGroup: null,
                inputType: OptionType.InputType.TEXT,
                displayOrder: 30,
                required: false,
                enabled:true,
                editable: true,
                global:false,
                placeHolder:null,
                defaultValue:null,
                custom:false,
                fieldClass:null,
        )
        nodeOptions << new OptionType(
                name: 'deploy folder',
                code: 'scvmm-node-deploy-folder',
                fieldContext: 'domain',
                fieldName: 'mountData',
                fieldCode: 'gomorpheus.optiontype.DeployFolder',
                fieldLabel: 'Deploy Folder',
                fieldGroup: null,
                inputType: OptionType.InputType.TEXT,
                displayOrder: 40,
                required: false,
                enabled:true,
                editable: true,
                global:false,
                placeHolder:null,
                helpTextI18nCode: "gomorpheus.help.deployFolder",
                defaultValue:null,
                custom:false,
                category:'provisionType.scvmm.custom',
                fieldClass:null
        )

        nodeOptions << new OptionType(
                code:'provisionType.scvmm.custom.containerType.statTypeCode',
                inputType: OptionType.InputType.HIDDEN,
                name:'stat type code',
                category:'provisionType.scvmm.custom',
                fieldName:'statTypeCode',
                fieldCode: 'gomorpheus.optiontype.StatTypeCode',
                fieldLabel:'Stat Type Code',
                fieldContext:'containerType',
                required:false,
                enabled:true,
                editable:false,
                global:false,
                defaultValue:'vm',
                custom:false,
                displayOrder:6,
                fieldClass:null
        )

        nodeOptions << new OptionType(
                code:'provisionType.scvmm.custom.containerType.logTypeCode',
                inputType: OptionType.InputType.HIDDEN,
                name:'log type code',
                category:'provisionType.scvmm.custom',
                fieldName:'logTypeCode',
                fieldCode: 'gomorpheus.optiontype.LogTypeCode',
                fieldLabel:'Log Type Code',
                fieldContext:'containerType',
                required:false,
                enabled:true,
                editable:false,
                global:false,
                defaultValue:'vm',
                custom:false,
                displayOrder:7,
                fieldClass:null
        )

        nodeOptions << new OptionType(
                code: "provisionType.scvmm.custom.containerType.serverType",
                inputType: OptionType.InputType.HIDDEN,
                name: 'server type',
                category: 'provisionType.scvmm.custom',
                fieldName: 'serverType',
                fieldCode: 'gomorpheus.optiontype.ServerType',
                fieldLabel: 'Server Type',
                fieldContext: 'containerType',
                required: false,
                enabled: true,
                editable: false,
                global: false,
                placeHolder: null,
                helpBlock: '',
                defaultValue: 'vm',
                custom: false,
                displayOrder: 140,
                fieldClass: null,
        )

        nodeOptions << new OptionType(
                code: 'provisionType.scvmm.custom.instanceTypeLayout.description',
                inputType: OptionType.InputType.HIDDEN,
                name: 'layout description',
                category: 'provisionType.scvmm.custom',
                fieldName: 'description',
                fieldCode: 'gomorpheus.optiontype.LayoutDescription',
                fieldLabel: 'Layout Description',
                fieldContext: 'instanceTypeLayout',
                required: false,
                enabled: true,
                editable: false,
                global: false,
                defaultValue: 'This will provision a single vm container',
                custom: false,
                displayOrder: 8,
                fieldClass: null
        )

        nodeOptions << new OptionType(
                code: 'provisionType.scvmm.custom.instanceType.backupType',
                inputType: OptionType.InputType.HIDDEN,
                name: 'backup type',
                category: 'provisionType.scvmm.custom',
                fieldName: 'backupType',
                fieldCode: 'gomorpheus.optiontype.BackupType',
                fieldLabel: 'Backup Type',
                fieldContext: 'instanceType',
                required: false,
                enabled: true,
                editable: false,
                global: false,
                defaultValue: 'scvmmSnapshot',
                custom: false,
                displayOrder: 5,
                fieldClass: null
        )

        return nodeOptions
    }

    /**
     * Provides a Collection of StorageVolumeTypes that are available for root StorageVolumes
     * @return Collection of StorageVolumeTypes
     */
    @Override
    Collection<StorageVolumeType> getRootVolumeStorageTypes() {
        context.async.storageVolume.storageVolumeType.list(
                new DataQuery().withFilter("code", "standard")).toList().blockingGet()
    }

    /**
     * Provides a Collection of StorageVolumeTypes that are available for data StorageVolumes
     * @return Collection of StorageVolumeTypes
     */
    @Override
    Collection<StorageVolumeType> getDataVolumeStorageTypes() {
        context.async.storageVolume.storageVolumeType.list(
				new DataQuery().withFilter("code", "standard")).toList().blockingGet()
    }

    /**
     * Provides a Collection of ${@link ServicePlan} related to this ProvisionProvider that can be seeded in.
     * Some clouds do not use this as they may be synced in from the public cloud. This is more of a factor for
     * On-Prem clouds that may wish to have some precanned plans provided for it.
     * @return Collection of ServicePlan sizes that can be seeded in at plugin startup.
     */
    @Override
    Collection<ServicePlan> getServicePlans() {
        def servicePlans = []

        servicePlans << new ServicePlan([code            : 'scvmm-1024', editable: true, name: '1 Core, 1GB Memory', description: '1 Core, 1GB Memory', sortOrder: 1,
                                         maxStorage      : 10l * 1024l * 1024l * 1024l, maxMemory: 1l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 1,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-2048', editable: true, name: '1 Core, 2GB Memory', description: '1 Core, 2GB Memory', sortOrder: 2,
                                         maxStorage      : 20l * 1024l * 1024l * 1024l, maxMemory: 2l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 1,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-4096', editable: true, name: '1 Core, 4GB Memory', description: '1 Core, 4GB Memory', sortOrder: 3,
                                         maxStorage      : 40l * 1024l * 1024l * 1024l, maxMemory: 4l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 1,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-8192', editable: true, name: '2 Core, 8GB Memory', description: '2 Core, 8GB Memory', sortOrder: 4,
                                         maxStorage      : 80l * 1024l * 1024l * 1024l, maxMemory: 8l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 2,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-16384', editable: true, name: '2 Core, 16GB Memory', description: '2 Core, 16GB Memory', sortOrder: 5,
                                         maxStorage      : 160l * 1024l * 1024l * 1024l, maxMemory: 16l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 2,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-24576', editable: true, name: '4 Core, 24GB Memory', description: '4 Core, 24GB Memory', sortOrder: 6,
                                         maxStorage      : 240l * 1024l * 1024l * 1024l, maxMemory: 24l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 4,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code            : 'scvmm-32768', editable: true, name: '4 Core, 32GB Memory', description: '4 Core, 32GB Memory', sortOrder: 7,
                                         maxStorage      : 320l * 1024l * 1024l * 1024l, maxMemory: 32l * 1024l * 1024l * 1024l, maxCpu: 0, maxCores: 4,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true])

        servicePlans << new ServicePlan([code       : 'scvmm-hypervisor', editable: false, name: 'SCVMM hypervisor', description: 'custom hypervisor plan', sortOrder: 100, hidden: true,
                                         maxCores   : 1, maxCpu: 1, maxStorage: 20l * 1024l * 1024l * 1024l, maxMemory: (long) (1l * 1024l * 1024l * 1024l), active: true,
                                         customCores: true, customMaxStorage: true, customMaxDataStorage: true, customMaxMemory: true])

        servicePlans << new ServicePlan([code            : 'internal-custom-scvmm', editable: false, name: 'Custom SCVMM', description: 'Custom SCVMM', sortOrder: 0,
                                         customMaxStorage: true, customMaxDataStorage: true, addVolumes: true, customCpu: true, customCores: true, customMaxMemory: true, deletable: false, provisionable: false,
                                         maxStorage      : 0l, maxMemory: 0l, maxCpu: 0])

        servicePlans
    }

    /**
     * Validates the provided provisioning options of a workload. A return of success = false will halt the
     * creation and display errors
     * @param opts options
     * @return Response from API. Errors should be returned in the errors Map with the key being the field name and the error
     * message as the value.
     */
    @Override
    ServiceResponse validateWorkload(Map opts) {
        def rtn = validateServerConfigOptions(opts)
        def storageError = vmmCloudStorageError(opts)
        if (storageError) {
            rtn.success = false
            rtn.errors['volume'] = storageError
        }
        return rtn
    }

    /**
     * With an SCVMM Cloud selected the SCVMM Cloud places the disks, so only Auto storage can be honoured. The wizard
     * sends every volume's datastoreId ('auto', 'autoCluster' or a datastore id) and the cloud as zoneId.
     */
    protected String vmmCloudStorageError(Map opts) {
        def zoneId = opts?.zoneId ?: opts?.cloud?.id ?: opts?.zone?.id
        def pinned = (opts?.volumes ?: []).any { vol ->
            def datastoreId = vol instanceof Map ? vol.datastoreId?.toString() : null
            datastoreId && !(datastoreId in ['auto', 'autoCluster', 'null', '-1'])
        }
        if (!zoneId || !pinned || !zoneId.toString().isLong()) {
            return null
        }
        Cloud cloud = context.services.cloud.get(zoneId.toString().toLong())
        return cloud?.regionCode ? VMM_CLOUD_DATASTORE_NOT_SUPPORTED : null
    }

    @Override
    ServiceResponse validateInstance(Instance instance, Map opts) {
        return validateServerConfigOptions(opts)
    }

    @Override
    ServiceResponse<PrepareInstanceResponse> prepareInstance(Instance instance, InstanceRequest instanceRequest, Map opts) {
        def response = new PrepareInstanceResponse(instance: instance, resources: [])
        return new ServiceResponse<PrepareInstanceResponse>(true, null, null, response)
    }

    @Override
    ServiceResponse<ProvisionResponse> runInstance(Instance instance, InstanceRequest instanceRequest, Map opts) {
        return new ServiceResponse<ProvisionResponse>(true, null, null, new ProvisionResponse(success: true))
    }

    @Override
    ServiceResponse<ProvisionResponse> updateInstance(Instance instance, InstanceRequest instanceRequest, Map opts) {
        return new ServiceResponse<ProvisionResponse>(true, null, null, new ProvisionResponse(success: true))
    }

    @Override
    ServiceResponse destroyInstance(Instance instance, Map opts) {
        if (!instance?.containers) {
            return ServiceResponse.success()
        }

        def deletedServers = [] as Set
        def errors = [:]
        instance.containers.each { Workload workload ->
            def workloadExternalId = workload?.server?.externalId
            if (!workloadExternalId || deletedServers.contains(workloadExternalId)) {
                return
            }
            deletedServers << workloadExternalId
            ServiceResponse removeResults = removeWorkload(workload, opts)
            if (!removeResults.success) {
                errors[(workload?.id ?: workloadExternalId) as String] = removeResults.msg ?: 'Failed to remove workload'
            }
        }
        if (errors) {
            return new ServiceResponse(false, 'Failed to destroy one or more SCVMM workloads', errors, null)
        }
        return ServiceResponse.success()
    }

    @Override
    ServiceResponse<PrepareCloneInstanceResponse> prepareCloneInstance(Instance instance, Map opts) {
        Workload sourceWorkload = instance?.containers?.first()
        ComputeServer sourceServer = sourceWorkload?.server
        if (!sourceServer?.externalId) {
            return new ServiceResponse<PrepareCloneInstanceResponse>(
                    false,
                    'Unable to prepare SCVMM clone: source server externalId is missing',
                    [externalId: 'Missing source server externalId for clone'],
                    null
            )
        }
        // A VM converted from discovered has no source image (MORPH-11751); core then resolves the image from the
        // instance layout, and runWorkload clones the VM directly if there is none. Embedded has no image requirement.
        VirtualImage sourceImage = sourceServer.sourceImage

        // Core hands this back to runWorkload as provisionOpts.cloneContainerId and it is resolved as a
        // Workload id, so it must be the source workload's id, not the source instance's id (MORPH-19193).
        def cloneResponse = new PrepareCloneInstanceResponse(
                instance: instance,
                image: sourceImage,
                cloneVmExternalId: sourceServer.externalId,
                cloneContainerId: sourceWorkload.id,
                snapshotToWorkloadMap: [:]
        )
        return new ServiceResponse<PrepareCloneInstanceResponse>(true, null, null, cloneResponse)
    }

    static final String CLOUD_INIT_CACHE_RESET_COMMAND = 'sudo rm -fr /etc/cloud/cloud.cfg.d/99-manual-cache.cfg /var/lib/cloud/sem/* /var/lib/cloud/instance /var/lib/cloud/instances/* ; sync'

    // Reset cloud-init's cache in the running Linux source (bash/sudo over SSH; Windows uses sysprep) so the clone boots as a new instance.
    // Returns true only if the cache was cleared; otherwise the clone must get its agent from Morpheus over SSH.
    protected boolean resetCloudInitCacheForClone(ComputeServer sourceServer) {
        def isLinuxCloudInit = sourceServer?.sourceImage?.isCloudInit() && sourceServer.serverOs?.platform == PlatformType.linux
        if (!isLinuxCloudInit || sourceServer.powerState == ComputeServer.PowerState.off) {
            log.debug("clone: skipping cloud-init cache reset for ${sourceServer?.name} (cloudInit=${sourceServer?.sourceImage?.isCloudInit()}, platform=${sourceServer?.serverOs?.platform}, power=${sourceServer?.powerState})")
            return false
        }
        try {
            def result = context.executeCommandOnServer(sourceServer, CLOUD_INIT_CACHE_RESET_COMMAND, false,
                    sourceServer.sshUsername, sourceServer.sshPassword, null, null, null, null, true, true).blockingGet()
            if (result?.success) {
                log.info("clone: cleared cloud-init cache on ${sourceServer.name} before clone")
                return true
            }
            log.warn("clone: could not clear cloud-init cache on ${sourceServer.name}: ${result?.error ?: result?.output}; Morpheus will install the agent on the clone")
        } catch (e) {
            log.warn("clone: cloud-init cache reset failed on ${sourceServer.name}: ${e.message}; Morpheus will install the agent on the clone", e)
        }
        return false
    }

    /**
     * This method is a key entry point in provisioning a workload. This could be a vm, a container, or something else.
     * Information associated with the passed Workload object is used to kick off the workload provision request
     * @param workload the Workload object we intend to provision along with some of the associated data needed to determine
     *                 how best to provision the workload
     * @param workloadRequest the RunWorkloadRequest object containing the various configurations that may be needed
     *                        in running the Workload
     * @param opts additional configuration options that may have been passed during provisioning
     * @return Response from API
     */
    @Override
    ServiceResponse<ProvisionResponse> runWorkload(Workload workload, WorkloadRequest workloadRequest, Map opts) {
        log.info "runWorkload: ${workload} ${workloadRequest} ${opts}"
		ProvisionResponse provisionResponse = new ProvisionResponse(
				success: true,
				installAgent: !opts?.noAgent,
				noAgent: opts?.noAgent
		)
		ServiceResponse<ProvisionResponse> rtn = new ServiceResponse()
        def server = workload.server
        def containerId = workload?.id
        Cloud cloud = server.cloud
		def scvmmOpts = [:]
		def cloneAgentViaCloudInit = false
		List<String> volumeWarnings = []
		List<Map> cloneWarnings = []
        try {
            def containerConfig = workload.getConfigMap()
			WorkloadType workloadType = context.services.workloadType.get(workload.workloadType.id)
            opts.server = workload.server

            def controllerNode = pickScvmmController(cloud)
            scvmmOpts = apiService.getScvmmCloudOpts(context, cloud, controllerNode)
            scvmmOpts.name = server.name
            def imageId
            def virtualImage = server.sourceImage

            scvmmOpts.controllerServerId = controllerNode.id
            def externalPoolId
            log.info("runWorkload: containerConfig.resourcePool: ${containerConfig?.resourcePool} server.resourcePool: ${server?.resourcePool?.code}")
            if (containerConfig.resourcePool || opts.cloneContainerId && workloadRequest.hasProperty("config")  && workloadRequest?.config?.resourcePoolId) {
                try {
                    def resourcePool = server.resourcePool
                    externalPoolId = resourcePool?.externalId
                } catch (exN) {
                    externalPoolId = containerConfig.resourcePool
                }
            }
            log.info("externalPoolId: ${externalPoolId}")

            // host, datastore configuration
            ComputeServer node
            Datastore datastore
            def volumePath, nodeId, highlyAvailable
            def storageVolumes = server.volumes
            def rootVolume = storageVolumes.find { it.rootVolume == true }
            def maxStorage = getContainerRootSize(workload)
            def maxMemory = workload.maxMemory ?: workload.instance.plan.maxMemory
            setDynamicMemory(scvmmOpts, workload.instance.plan)
            Workload cloneContainer = null
            try {
                if (opts.cloneContainerId) {
                    cloneContainer = context.services.workload.get(opts.cloneContainerId.toLong())
                    if (!cloneContainer?.server) {
                        provisionResponse.setError("Unable to locate source workload ${opts.cloneContainerId} for clone")
                        return new ServiceResponse(success: false, msg: provisionResponse.message, error: provisionResponse.message, data: provisionResponse)
                    }
                    assertCloneHostEligible(cloneContainer.server, containerConfig.hostId)
                    cloneContainer.server.volumes?.eachWithIndex { vol, i ->
                        server.volumes[i].datastore = vol.datastore
                        context.services.storageVolume.save(server.volumes[i])
                    }
                }

                scvmmOpts.volumePaths = []

                (node, datastore, volumePath, highlyAvailable) = getHostAndDatastore(cloud, server.account, externalPoolId, containerConfig.hostId, rootVolume?.datastore, rootVolume?.datastoreOption, maxStorage, workload.instance.site?.id, maxMemory)
                nodeId = node?.id
                scvmmOpts.datastoreId = datastore?.externalId
                scvmmOpts.hostExternalId = node?.externalId
                scvmmOpts.volumePath = volumePath
                scvmmOpts.volumePaths << volumePath
                log.debug("scvmmOpts: ${scvmmOpts}")

                if (rootVolume) {
                    rootVolume.datastore = datastore
                    context.services.storageVolume.save(rootVolume)
                }

                List<Datastore> volumeDatastores = [datastore]
                List<ComputeServer> volumeNodes = [node]
                storageVolumes?.each { vol ->
                    if (!vol.rootVolume) {
                        def tmpNode, tmpDatastore, tmpVolumePath, tmpHighlyAvailable
                        (tmpNode, tmpDatastore, tmpVolumePath, tmpHighlyAvailable) = getHostAndDatastore(cloud, server.account, externalPoolId, containerConfig.hostId ?: nodeId, vol?.datastore, vol?.datastoreOption, maxStorage, workload.instance.site?.id, maxMemory)
                        volumeDatastores << tmpDatastore
                        volumeNodes << tmpNode
                        vol.datastore = tmpDatastore
                        if (tmpVolumePath) {
                            vol.volumePath = tmpVolumePath
                            scvmmOpts.volumePaths << tmpVolumePath
                        }
                        context.services.storageVolume.save(vol)
                    }
                }
                scvmmOpts.highlyAvailable = resolveHighlyAvailable(externalPoolId, volumeDatastores, volumeNodes)
                log.info("highlyAvailable: ${scvmmOpts.highlyAvailable}")
            } catch (e) {
                log.error("Error in determining host and datastore: {}", e.message, e)
                def errorMessage = e.message ?: 'Error in determining host and datastore'
                server.statusMessage = errorMessage
                provisionResponse.setError(errorMessage)
                return new ServiceResponse(success: false, msg: errorMessage, error: errorMessage, data: provisionResponse)
            }

            scvmmOpts += apiService.getScvmmControllerOpts(cloud, controllerNode)
            if (containerConfig.template || virtualImage?.id) {
				if(containerConfig.template) {
					virtualImage = context.services.virtualImage.get(containerConfig.template?.toLong())
				}

                scvmmOpts.scvmmGeneration = virtualImage?.getConfigProperty('generation') ?: 'generation1'
                scvmmOpts.isSyncdImage = virtualImage?.refType == 'ComputeZone'
                scvmmOpts.isTemplate = !(virtualImage?.remotePath != null) && !virtualImage?.systemImage
                scvmmOpts.templateId = virtualImage?.externalId
                if (scvmmOpts.isSyncdImage) {
                    scvmmOpts.diskExternalIdMappings = getDiskExternalIds(virtualImage, cloud)
                    imageId = scvmmOpts.diskExternalIdMappings.find { it.rootVolume == true }.externalId
                } else {
                    imageId = virtualImage.externalId
                }
                log.debug("imageId: ${imageId}")
                if (!imageId) { //If its userUploaded and still needs uploaded
                    def cloudFiles = context.async.virtualImage.getVirtualImageFiles(virtualImage).blockingGet()
                    log.debug("cloudFiles?.size(): ${cloudFiles?.size()}")
                    if (cloudFiles?.size() == 0) {
                        server.statusMessage = 'Failed to find cloud files'
                        provisionResponse.setError("Cloud files could not be found for ${virtualImage}")
                    }
                    def containerImage = [
                            name          : virtualImage.name ?: workload.workloadType.imageCode,
                            minDisk       : 5,
                            minRam        : 512 * ComputeUtility.ONE_MEGABYTE,
                            virtualImageId: virtualImage.id,
                            tags          : 'morpheus, ubuntu',
                            imageType     : virtualImage.imageType,
                            containerType : 'vhd',
                            cloudFiles    : cloudFiles
                    ]
                    scvmmOpts.image = containerImage
                    scvmmOpts.userId = workload.instance.createdBy?.id
                    log.debug "scvmmOpts: ${scvmmOpts}"
                    def imageResults = apiService.insertContainerImage(scvmmOpts)
                    log.debug("imageResults: ${imageResults}")
                    if (imageResults.success == true) {
                        imageId = imageResults.imageId
                        def locationConfig = [
                                virtualImage: virtualImage,
                                code        : "scvmm.image.${cloud.id}.${virtualImage.externalId}",
                                internalId  : virtualImage.externalId,
                                externalId  : virtualImage.externalId,
                                imageName   : virtualImage.name
                        ]
                        VirtualImageLocation location = new VirtualImageLocation(locationConfig)
                        context.services.virtualImage.location.create(location)
                    } else {
                        provisionResponse.success = false
                    }
                }
                if (cloneContainer) {
                    // The clone script copies only the source's disks; volumes added in the wizard are attached afterwards
                    def sourceDataDiskCount = getContainerDataDiskList(cloneContainer)?.size() ?: 0
                    scvmmOpts.expectedCreatedDiskCount = 1 + sourceDataDiskCount
                    def cloneDiskPlan = buildCloneDiskPlan(workload, cloneContainer)
                    if (cloneDiskPlan) {
                        scvmmOpts.cloneDiskPlan = cloneDiskPlan
                        scvmmOpts.additionalTemplateDisks = cloneDiskPlanAttachList(cloneDiskPlan, sourceDataDiskCount)
                        log.info("clone: ${cloneDiskPlan.inherited.size()} inherited, ${cloneDiskPlan.added.size()} new and ${cloneDiskPlan.removedSourceExternalIds.size()} removed data volume(s)")
                    } else {
                        scvmmOpts.additionalTemplateDisks = additionalTemplateDisksConfig(workload, scvmmOpts, sourceDataDiskCount)
                    }
                    log.info("clone: ${scvmmOpts.additionalTemplateDisks.size()} volume(s) to attach after cloning (source data disks: ${sourceDataDiskCount})")
                } else if (scvmmOpts.templateId && scvmmOpts.isSyncdImage) {
                    // Determine if any additional data disks were added to the template
                    scvmmOpts.additionalTemplateDisks = additionalTemplateDisksConfig(workload, scvmmOpts)
                    log.debug "scvmmOpts.additionalTemplateDisks ${scvmmOpts.additionalTemplateDisks}"
                }
            }
            log.debug("imageId2: ${imageId}")
            // Clone of a VM converted from discovered whose layout has no catalog image: there is no image to deploy,
            // so clone the source VM as-is with its own generation (MORPH-11751). A resolved image that failed to upload
            // still fails below.
            ComputeServer imagelessCloneSource = null
            if (!imageId && opts.cloneContainerId && !containerConfig.template && !virtualImage?.id) {
                def cloneSourceRef = context.services.workload.get(opts.cloneContainerId.toLong())?.server
                imagelessCloneSource = cloneSourceRef ? (context.services.computeServer.get(cloneSourceRef.id) ?: cloneSourceRef) : null
                if (imagelessCloneSource) {
                    scvmmOpts.scvmmGeneration = imagelessCloneSource.getConfigProperty('generation') ?: 'generation1'
                    log.info("clone: source ${imagelessCloneSource.name} has no image (converted VM); cloning VM ${imagelessCloneSource.externalId} directly as ${scvmmOpts.scvmmGeneration}")
                }
            }
            if (imageId || imagelessCloneSource) {
                scvmmOpts.isSysprep = virtualImage?.isSysprep
                if (scvmmOpts.isSysprep) {
                    // Need to lookup the OS name
                    scvmmOpts.OSName = apiService.getMapScvmmOsType(virtualImage.osType.code, false)
                }
				opts.installAgent = (virtualImage ? virtualImage.installAgent : true) && !workloadRequest.cloudConfigOpts?.noAgent
				// If the image is an ISO or VMTools not installed, we need to skip network wait
				opts.skipNetworkWait = !imagelessCloneSource && (virtualImage?.imageType == 'iso' || !virtualImage?.vmToolsInstalled)
                //user config
                def userGroups = workload.instance.userGroups?.toList() ?: []
                if (workload.instance.userGroup && userGroups.contains(workload.instance.userGroup) == false) {
                    userGroups << workload.instance.userGroup
                }
                server.sourceImage = virtualImage
                server.externalId = scvmmOpts.name
                server.parentServer = node
                server.serverOs = server.serverOs ?: (virtualImage ? virtualImage.osType : imagelessCloneSource?.serverOs)
				def osplatform = virtualImage?.osType?.platform?.toString()?.toLowerCase() ?: virtualImage?.platform?.toString()?.toLowerCase() ?:
						imagelessCloneSource?.serverOs?.platform?.toString()?.toLowerCase() ?: imagelessCloneSource?.osType?.toLowerCase()
				server.osType = ['windows', 'osx'].contains(osplatform) ? osplatform : 'linux'
                def newType = this.findVmNodeServerTypeForCloud(cloud.id, server.osType, PROVISION_TYPE_CODE)
                if (newType && server.computeServerType != newType)
                    server.computeServerType = newType
                server = saveAndGetMorpheusServer(server, true)
                scvmmOpts.imageId = imageId
                scvmmOpts.server = server
                scvmmOpts += getScvmmContainerOpts(workload)
                // For managed/brownfield VMs, container configMap may be stale;
                // prefer clone request (opts) so user UI selections take precedence.
                def resolvedCapabilityProfile = opts?.config?.scvmmCapabilityProfile ?: opts?.scvmmCapabilityProfile ?: scvmmOpts.scvmmCapabilityProfile
                if (resolvedCapabilityProfile) scvmmOpts.scvmmCapabilityProfile = resolvedCapabilityProfile
                def resolvedNetworkId = opts?.config?.scvmmNetworkId ?: opts?.scvmmNetworkId ?: scvmmOpts.containerConfig?.networkId
                if (resolvedNetworkId) scvmmOpts.networkId = resolvedNetworkId
                def resolvedNetworkInterfaces = opts?.networkInterfaces ?: scvmmOpts.containerConfig?.networkInterfaces ?: []
                scvmmOpts.networkInterfaces = resolvedNetworkInterfaces
                if (opts?.config?.scvmmGeneration) scvmmOpts.scvmmGeneration = opts.config.scvmmGeneration
                def resolvedHostId = opts?.config?.scvmmHostId ?: opts?.scvmmHostId ?: scvmmOpts.hostId
                if (resolvedHostId) scvmmOpts.hostId = resolvedHostId
                scvmmOpts.hostname = server.getExternalHostname()
                scvmmOpts.domainName = server.getExternalDomain()
                scvmmOpts.fqdn = scvmmOpts.hostname
                if (scvmmOpts.domainName) {
                    scvmmOpts.fqdn += '.' + scvmmOpts.domainName
                }
                scvmmOpts.networkConfig = opts.networkConfig
                if (scvmmOpts.networkConfig?.primaryInterface) {
                    resolveInterfacePoolType(scvmmOpts.networkConfig.primaryInterface, 'primary')
                }
                scvmmOpts.networkConfig?.extraInterfaces?.eachWithIndex { extraInterface, idx ->
                    resolveInterfacePoolType(extraInterface, "extra${idx}")
                }
                workloadRequest.cloudConfigOpts.licenses
                scvmmOpts.licenses = workloadRequest.cloudConfigOpts.licenses
                log.debug("scvmmOpts.licenses: ${scvmmOpts.licenses}")
                if (scvmmOpts.licenses) {
                    def license = scvmmOpts.licenses[0]
                    scvmmOpts.license = [fullName: license.fullName, productKey: license.licenseKey, orgName: license.orgName]
                }


                if (virtualImage?.isCloudInit || scvmmOpts.isSysprep) {
                    def initOptions = constructCloudInitOptions(workload, workloadRequest, opts.installAgent, scvmmOpts.platform, virtualImage, scvmmOpts.networkConfig, scvmmOpts.licenses, scvmmOpts)
                    scvmmOpts.cloudConfigUser = initOptions.cloudConfigUser
                    scvmmOpts.cloudConfigMeta = initOptions.cloudConfigMeta
                    scvmmOpts.cloudConfigBytes = initOptions.cloudConfigBytes
                    scvmmOpts.cloudConfigNetwork = initOptions.cloudConfigNetwork
                    if (initOptions.licenseApplied) {
                        opts.licenseApplied = true
                    }
                    opts.unattendCustomized = initOptions.unattendCustomized
                }
                // If cloning.. gotta stop it first
                CloneContext cloneContext = null
                Map clonePlans = null
                if (opts.cloneContainerId) {
                    Workload parentContainer = context.services.workload.get(opts.cloneContainerId.toLong())
                    // MORPH-20363: plan what the clone wizard changed while the source is still untouched; fail fast
                    cloneContext = buildCloneContext(scvmmOpts, server, parentContainer.server.externalId)
                    def clonePlan = getCloneReconciler().plan(cloneContext)
                    if (clonePlan.success != true) {
                        server.statusMessage = clonePlan.error
                        context.async.computeServer.save(server).blockingGet()
                        throw new IllegalStateException(clonePlan.error?.toString())
                    }
                    clonePlans = clonePlan.plans as Map
                    scvmmOpts.clonePlans = clonePlans
                    scvmmOpts.cloneContainerId = parentContainer.id
                    scvmmOpts.cloneVMId = parentContainer.server.externalId
                    // Must run while the source is still up, before it is stopped for the clone
                    def cloudInitCacheReset = resetCloudInitCacheForClone(context.services.computeServer.get(parentContainer.server.id))
                    if (parentContainer.status == Workload.Status.running) {
                        stopWorkload(parentContainer)
                        scvmmOpts.startClonedVM = true
                    }
                    log.debug "Handling startup of the original VM"
                    def cloneBaseOpts = [:]
                    cloneBaseOpts.cloudInitIsoNeeded = (parentContainer.server.sourceImage && parentContainer.server.sourceImage.isCloudInit && parentContainer.server.serverOs?.platform != 'windows')
                    if (cloneBaseOpts.cloudInitIsoNeeded) {
                        def parentCloudConfig = cloudConfigSourceForCloneParent(parentContainer.server)
                        def initOptions = constructCloudInitOptions(parentContainer, workloadRequest, opts.installAgent, scvmmOpts.platform, virtualImage, scvmmOpts.networkConfig, scvmmOpts.licenses, scvmmOpts, parentCloudConfig)
                        // Cloud-init installs the clone's agent only if it will re-run (cache cleared); else Morpheus does over SSH
                        cloneAgentViaCloudInit = (cloudInitCacheReset && opts.installAgent == true && initOptions.installAgent == false)
                        def clonedScvmmOpts = apiService.getScvmmCloudOpts(context, cloud, controllerNode)
                        clonedScvmmOpts += apiService.getScvmmControllerOpts(cloud, controllerNode)
                        clonedScvmmOpts += getScvmmContainerOpts(parentContainer)
                        cloneBaseOpts.imageFolderName = clonedScvmmOpts.serverFolder
                        cloneBaseOpts.diskFolder = "${clonedScvmmOpts.diskRoot}\\${cloneBaseOpts.imageFolderName}"
                        cloneBaseOpts.cloudConfigBytes = initOptions.cloudConfigBytes
                        cloneBaseOpts.cloudConfigNetwork = initOptions.cloudConfigNetwork
                        cloneBaseOpts.clonedScvmmOpts = clonedScvmmOpts
                        cloneBaseOpts.clonedScvmmOpts.controllerServerId = controllerNode.id
                        if (initOptions.licenseApplied) {
                            opts.licenseApplied = true
                        }
                        opts.unattendCustomized = initOptions.unattendCustomized
                    }
                    scvmmOpts.cloneBaseOpts = cloneBaseOpts
                }
                log.debug("create server: ${scvmmOpts}")
                def createResults = apiService.createServer(scvmmOpts)
                log.debug("createResults: ${createResults}")
                scvmmOpts.deleteDvdOnComplete = createResults.deleteDvdOnComplete
                // Clone only: both the clone's and the source's ISOs stay mounted until finalizeWorkload so cloud-init
                // can read them (the source re-runs cloud-init on restart after its cache reset).
                scvmmOpts.cloneBaseResults = createResults.cloneBaseResults
				// Adding the deleteDvdOnComplete to the workload config for future reference in the finalize step.
				// This is done as adding it to scvmmOpts above doesn't persist it anywhere.
				def workloadConfig = workload.configMap
				workloadConfig.deleteDvdOnComplete = createResults.deleteDvdOnComplete
				if (scvmmOpts.cloneVMId && createResults.cloneBaseResults?.cloudInitIsoPath) {
					workloadConfig.cloneParentDvdCleanup = [externalId: scvmmOpts.cloneVMId, deleteIso: createResults.cloneBaseResults.cloudInitIsoPath]
				}
				workload.setConfigMap(workloadConfig)
				context.async.workload.save(workload).blockingGet()
                if (createResults.success == true) {
                    node = context.services.computeServer.get(nodeId)
                    if (createResults.server) {
                        def serverDisks = createResults.server.disks
                        if (serverDisks && server.volumes) {
                            storageVolumes = server.volumes
                            rootVolume = storageVolumes.find { it.rootVolume == true }
                            rootVolume.externalId = serverDisks.diskMetaData[serverDisks.osDisk?.externalId]?.VhdID
							context.services.storageVolume.save(rootVolume)
                            // Fix up the externalId.. initially set to the VirtualDiskDrive ID.. now setting to VirtualHardDisk ID
                            rootVolume.datastore = loadDatastoreForVolume(cloud, serverDisks.diskMetaData[rootVolume.externalId]?.HostVolumeId, serverDisks.diskMetaData[rootVolume.externalId]?.FileShareId, serverDisks.diskMetaData[rootVolume.externalId]?.PartitionUniqueId) ?: rootVolume.datastore
							context.services.storageVolume.save(rootVolume)
							storageVolumes.each { storageVolume ->
                                def dataDisk = serverDisks.dataDisks.find { it.id == storageVolume.id }
                                if (dataDisk) {
                                    def newExternalId = serverDisks.diskMetaData[dataDisk.externalId]?.VhdID
                                    if (newExternalId) {
                                        storageVolume.externalId = newExternalId
                                    }
                                    // Ensure the datastore is set
                                    storageVolume.datastore = loadDatastoreForVolume(cloud, serverDisks.diskMetaData[storageVolume.externalId]?.HostVolumeId, serverDisks.diskMetaData[storageVolume.externalId]?.FileShareId, serverDisks.diskMetaData[storageVolume.externalId]?.PartitionUniqueId) ?: storageVolume.datastore
									context.services.storageVolume.save(storageVolume)
								}
                            }
                        }
						volumeWarnings = removeFailedVolumes(server, createResults, scvmmOpts)
						server = context.services.computeServer.get(server.id)
						server.externalId = createResults.server.id
						server.internalId = createResults.server.VMId
						server.parentServer = node
						if (cloud.getConfigProperty('enableVnc')) {
							// Hypervisor (VMConnect) console credentials; consoleHost is refreshed to the actual
							// Hyper-V host in refreshServerPlacement once SCVMM reports final placement.
							server.consoleHost = MorpheusUtil.getConsoleHost(server.parentServer)
							server.consoleType = 'vmrdp'
							server.consoleUsername = MorpheusUtil.getConsoleUsername(cloud)
							server.consolePassword = MorpheusUtil.getConsolePassword(cloud)
							server.consolePort = 2179
						}
						server.osDevice = '/dev/sda'
						server.dataDevice = '/dev/sda'
						server.lvmEnabled = false
						server.managed = true
						server.capacityInfo = new ComputeCapacityInfo(maxCores: scvmmOpts.maxCores, maxMemory: scvmmOpts.maxMemory, maxStorage: scvmmOpts.maxTotalStorage)
						server.status = 'provisioned'
						MorpheusUtil.saveAndGetMorpheusServer(context, server)

						// MORPH-20363: make the powered-off clone match the wizard before its first start
						if (clonePlans) {
							cloneWarnings = applyCloneWizardChanges(cloneContext, clonePlans, createResults.server.id?.toString())
						}

						// start it
						log.info("Starting Server  ${scvmmOpts.name}")
						apiService.startServer(scvmmOpts, scvmmOpts.externalId)
						provisionResponse.success = true
						// Cloud-init installs the agent on Linux VMs (clones only when agent mode is cloud-init); otherwise Morpheus does
						if (server?.platform == 'linux' && (!scvmmOpts.cloneVMId || cloneAgentViaCloudInit)) {
							provisionResponse.installAgent = false
						}
						log.debug("provisionResponse.success: ${provisionResponse.success}")
                    } else {
                        if (createResults.server?.externalId) {
                            // we did create a vm though so we need to bind it to the server
                            server.externalId = createResults.server.externalId
                        }
                        server.statusMessage = 'Failed to create server'
                        context.async.computeServer.save(server).blockingGet()
                        provisionResponse.setError(server.statusMessage)
                    }
                } else {
                    server.statusMessage = createResults.errorMsg ?: 'Unknown error creating server'
                    context.async.computeServer.save(server).blockingGet()
                    provisionResponse.setError(server.statusMessage)
                }
            } else {
                server.statusMessage = 'Failed to upload image'
                context.async.computeServer.save(server).blockingGet()
                provisionResponse.setError(server.statusMessage)
            }

			if (provisionResponse.success != true) {
				rtn.success = false
				rtn.msg = provisionResponse.message ?: 'vm config error'
				rtn.error = provisionResponse.message
				rtn.data = provisionResponse
            } else {
				rtn.success = true
				rtn.data = provisionResponse
            }

			if (provisionResponse.success) {
				reportVolumeWarnings(workloadRequest.process, volumeWarnings)
				cloneWarnings.each { Map group -> reportProcessWarnings(workloadRequest.process, group.type as ProcessEvent.ProcessType, group.status?.toString(), group.warnings as List<String>) }
				def status = provisionResponse.skipNetworkWait ? 'waiting for server status' : 'waiting for network'
				context.process.startProcessStep(workloadRequest.process,
						new ProcessEvent(type: ProcessEvent.ProcessType.provisionNetwork), status).blockingGet()
			}
        } catch (e) {
            log.error("runWorkload error:${e}", e)
            provisionResponse.setError(e.message)
			rtn.success = false
			rtn.msg = e.message
			rtn.error = e.message
			rtn.data = provisionResponse
        } finally {
			// Handle cleanup operations for a clone VM
			cloneParentCleanup(scvmmOpts, rtn)
		}
		return rtn
    }

	// A data disk SCVMM couldn't add is not fatal: the VM is usable, so its Morpheus volume is dropped (the guest will
	// never see it) and the reason is returned for the customer instead of failing the whole provision.
	protected List<String> removeFailedVolumes(ComputeServer server, Map createResults, Map scvmmOpts) {
		def warnings = []
		createResults.failedDisks?.each { Map failed ->
			def reason = failed.error?.toString()?.replaceAll(/[.\s]+$/, '') ?: 'unknown error'
			def sizeGb = ((failed.diskSize ?: 0L) as Long).intdiv(ComputeUtility.ONE_GIGABYTE)
			def volume = failed.volumeId != null ? server.volumes?.find { it.id?.toString() == failed.volumeId.toString() } : null
			def removed = false
			if (volume) {
				try {
					removed = context.async.storageVolume.remove([volume], server, true).blockingGet()
				} catch (e) {
					log.error("Unable to remove volume ${volume.id} after its disk failed to attach: ${e.message}", e)
				}
			}
			if (removed) {
				if (scvmmOpts.maxTotalStorage) {
					scvmmOpts.maxTotalStorage = scvmmOpts.maxTotalStorage - (volume.maxStorage ?: 0L)
				}
				warnings << "Volume '${volume.name}' (${sizeGb} GB) could not be added to the VM: ${reason}. It has been removed from this instance; add it again with Reconfigure once the issue is resolved.".toString()
			} else {
				warnings << "A ${sizeGb} GB volume could not be added to the VM: ${reason}. If it is still listed under Storage it is not attached to the VM; remove it and add it again with Reconfigure once the issue is resolved.".toString()
			}
		}
		warnings.addAll(createResults.diskWarnings ?: [])
		warnings.each { log.warn("runWorkload: ${it}") }
		warnings
	}

	// Core shows a successful provision's returned message nowhere, so warnings go into the instance History as a
	// completed "volumes" step whose output carries the reason.
	protected void reportVolumeWarnings(com.morpheusdata.model.Process process, List<String> warnings) {
		reportProcessWarnings(process, ProcessEvent.ProcessType.provisionVolumes, 'adding volumes', warnings)
	}

	protected void reportProcessWarnings(com.morpheusdata.model.Process process, ProcessEvent.ProcessType type, String status, List<String> warnings) {
		if (!warnings || !process) {
			return
		}
		def text = warnings.collect { "WARNING: ${it}" }.join('\n')
		try {
			context.process.startProcessStep(process, new ProcessEvent(type: type, message: text), status).blockingGet()
			context.process.endProcessStep(process, com.morpheusdata.core.MorpheusProcessService.STATUS_COMPLETE, text).blockingGet()
		} catch (e) {
			log.error("Unable to record warnings in the instance history: ${e.message}", e)
		}
	}

	protected CloneWizardReconciler getCloneReconciler() {
		return CloneWizardReconciler.forScvmm()
	}

	protected CloneContext buildCloneContext(Map scvmmOpts, ComputeServer server, String sourceVmId) {
		return new CloneContext(morpheusContext: context, apiService: apiService, poolIpHelper: getPoolIpHelper(), scvmmOpts: scvmmOpts,
				server: server, sourceVmId: sourceVmId, networkConfig: scvmmOpts.networkConfig as Map)
	}

	// MORPH-20363: applies each clone wizard aspect to the powered-off clone and updates Morpheus to match.
	// Per-item problems are returned as History warning groups; they don't fail the clone.
	protected List<Map> applyCloneWizardChanges(CloneContext cloneContext, Map clonePlans, String cloneVmId) {
		try {
			cloneContext.cloneVmId = cloneVmId
			cloneContext.server = context.services.computeServer.get(cloneContext.server.id)
			def reconciler = getCloneReconciler()
			def results = reconciler.applyBeforeStart(cloneContext, clonePlans)
			def groups = reconciler.reconcileRecords(cloneContext, clonePlans, results)
			groups.each { group -> group.warnings.each { log.warn("runWorkload: ${it}") } }
			return groups
		} catch (e) {
			log.error("runWorkload: unable to apply the clone wizard changes to ${cloneVmId}: ${e.message}", e)
			return [[type: ProcessEvent.ProcessType.provision, status: 'configuring clone',
					 warnings: ["The clone was created but the changes made in the clone wizard could not all be applied: ${e.message}. Check its network interfaces and use Reconfigure if needed.".toString()]]]
		}
	}

	private cloneParentCleanup(Map<String, Object> scvmmOpts, ServiceResponse rtn) {
		if (scvmmOpts.cloneVMId && scvmmOpts.cloneContainerId) {
			try {
				// Start the parent VM if needed
				if (scvmmOpts.startClonedVM) {
					log.debug "Handling startup of the original VM: ${scvmmOpts.cloneVMId}"
					def startServerOpts = [async: true]
					if (scvmmOpts.cloneBaseOpts?.clonedScvmmOpts) {
						startServerOpts += scvmmOpts.cloneBaseOpts.clonedScvmmOpts
					}
					def startResults = apiService.startServer(startServerOpts, scvmmOpts.cloneVMId)
					if (!startResults.success) {
						log.error "Failed to start the parent VM ${scvmmOpts.cloneVMId}: ${startResults.msg}"
					}
					Workload savedContainer = context.services.workload.find(new DataQuery().withFilter("id", scvmmOpts.cloneContainerId.toLong()))
					if (savedContainer) {
						savedContainer.userStatus = Workload.Status.running.toString()
						savedContainer.status = Workload.Status.running
						context.services.workload.save(savedContainer)
					}
					ComputeServer savedServer = context.services.computeServer.get(savedContainer.server?.id)
					if (savedServer) {
						context.async.computeServer.updatePowerState(savedServer.id, ComputeServer.PowerState.on)
					}
				}

				// On success the source's DVD/ISO is cleaned up in finalizeWorkload; on failure nothing finalizes, so do it now
				if (!rtn.success && scvmmOpts.cloneBaseOpts?.clonedScvmmOpts) {
					log.debug "Checking for DVD/ISO cleanup on parent VM: ${scvmmOpts.cloneVMId}"
					def setCdromResults = apiService.setCdrom(scvmmOpts.cloneBaseOpts.clonedScvmmOpts)
					if (!setCdromResults.success) {
						log.error "Failed to unmount DVD of parent VM. Please unmount manually as this may cause issues for further clone operations."
					}
					def parentIsoPath = scvmmOpts.cloneBaseResults?.cloudInitIsoPath
					if (parentIsoPath) {
						log.debug "Deleting ISO of parent VM: ${parentIsoPath}"
						apiService.deleteIso(scvmmOpts.cloneBaseOpts.clonedScvmmOpts, parentIsoPath)
					}
				}
			} catch (Exception ex) {
				log.error("Error during parent VM cleanup for ${scvmmOpts.cloneVMId}: ${ex.message}", ex)
				rtn.warning = true
				rtn.msg = "Error during parent VM cleanup for ${scvmmOpts.cloneVMId}: ${ex.message}"
			}
		}
	}

	def getUserAddedVolumes(workload) {
		def configs = workload.configs
		if (configs instanceof String) {
			configs = new JsonSlurper().parseText(configs)
		}
		def volumesList = configs?.volumes ?: []
		def storageVolumeProps = StorageVolume.metaClass.properties*.name as Set
		def nonRootVolumes = volumesList.findAll { !it.rootVolume }
		def nonRootCount = nonRootVolumes.size()
		def storageVolumes = volumesList.findAll { !it.rootVolume }.collect { volMap ->
			def filteredVolMap = volMap.findAll { k, v -> storageVolumeProps.contains(k) }
			if (filteredVolMap.id == -1) {
				new StorageVolume(filteredVolMap)
			}
		}.findAll {it != null }
		return [count: nonRootCount, volumes: storageVolumes]
	}

    def additionalTemplateDisksConfig(Workload workload, scvmmOpts, Integer cloneSourceDataDiskCount = null) {
        // Determine what additional disks need to be added after provisioning
        def additionalTemplateDisks = []
		def totalDataVolsAndNewVols = getUserAddedVolumes(workload)
		def totalDataVols = totalDataVolsAndNewVols.count
		def userAddedVolumes = totalDataVolsAndNewVols.volumes
        def dataDisks = getContainerDataDiskList(workload)
        log.debug "dataDisks: ${dataDisks} ${dataDisks?.size()}"

		if (cloneSourceDataDiskCount != null) {
			return cloneAdditionalDisksConfig(dataDisks ?: [], userAddedVolumes, cloneSourceDataDiskCount)
		}

		// if totalDataVols == getUserAddedVolumes its a new vm creation
		// else its a clone and we only want to add the new volumes
		def nonRootAdditionalVolumes = []
		if (totalDataVols == userAddedVolumes.size()) {
			log.debug "New VM creation - adding all non root volumes"
			nonRootAdditionalVolumes = dataDisks
		} else {
			log.debug "Clone Scenario - adding all user added volumes"
			nonRootAdditionalVolumes = userAddedVolumes
		}

		// scvmmOpts.diskExternalIdMappings will usually contain the virtualImage disk externalId
        def diskExternalIdMappings = scvmmOpts.diskExternalIdMappings ?: []
        def additionalDisksRequired = dataDisks?.size() + 1 > diskExternalIdMappings?.size()
        def busNumber = '0'
        if (additionalDisksRequired) {
            def diskCounter = diskExternalIdMappings.size()
			// These new volumes will be added after the VM is created.
			nonRootAdditionalVolumes?.eachWithIndex { StorageVolume sv, index ->
				additionalTemplateDisks << [idx: index + 1, diskCounter: diskCounter, diskSize: sv.maxStorage, busNumber: busNumber, volumeId: (sv.id != null && sv.id > 0) ? sv.id : null]
				diskCounter++

            }
        }

        log.debug "returning additionalTemplateDisks ${additionalTemplateDisks}"
        additionalTemplateDisks
    }

    // Classifies each clone data volume by identity rather than position. Core names the StorageVolume built from
    // config volumes[i] "morpheus-vol-<instanceId>-<workloadId>-<i>"; a config entry carrying a source data volume's
    // id is inherited (SCVMM's clone already has a copy), anything else is new. Source data volumes the request no
    // longer references were removed in the wizard. Returns null if a clone volume can't be located, so the caller
    // falls back to the count-based behaviour.
    protected Map buildCloneDiskPlan(Workload workload, Workload sourceWorkload) {
        def configs = workload.configs
        if (configs instanceof String) {
            configs = new JsonSlurper().parseText(configs)
        }
        List configVolumes = configs?.volumes ?: []
        def cloneVolumes = workload.server?.volumes ?: []
        def sourceDataVolumes = getContainerDataDiskList(sourceWorkload) ?: []
        def uniqueIdPrefix = "morpheus-vol-${workload.instance?.id}-${workload.id}-"
        def inherited = []
        def added = []
        for (int i = 0; i < configVolumes.size(); i++) {
            def configVolume = configVolumes[i]
            if (configVolume.rootVolume) {
                continue
            }
            def cloneVolume = cloneVolumes.find { it.uniqueId == "${uniqueIdPrefix}${i}".toString() }
            if (!cloneVolume) {
                log.warn("clone: no volume with uniqueId ${uniqueIdPrefix}${i}; mapping clone disks by count")
                return null
            }
            def configId = configVolume.id?.toString()?.isLong() ? configVolume.id.toString().toLong() : null
            def sourceVolume = (configId != null && configId > 0) ? sourceDataVolumes.find { it.id == configId } : null
            if (sourceVolume) {
                inherited << [volumeId: cloneVolume.id, sourceExternalId: sourceVolume.externalId]
            } else {
                added << [volumeId: cloneVolume.id, diskSize: cloneVolume.maxStorage]
            }
        }
        def keptSourceExternalIds = inherited*.sourceExternalId as Set
        def removedSourceVolumes = sourceDataVolumes.findAll { !(it.externalId in keptSourceExternalIds) }
        removedSourceVolumes.findAll { !it.externalId }.each {
            log.warn("clone: removed source volume ${it.id} has no externalId; its copy stays on the clone")
        }
        [inherited: inherited, added: added, removedSourceExternalIds: removedSourceVolumes*.externalId.findAll()]
    }

    protected static List<Map> cloneDiskPlanAttachList(Map cloneDiskPlan, int sourceDataDiskCount) {
        def diskCounter = 1 + sourceDataDiskCount
        def rtn = []
        cloneDiskPlan.added.eachWithIndex { Map vol, int index ->
            rtn << [idx: index + 1, diskCounter: diskCounter++, diskSize: vol.diskSize, busNumber: '0', volumeId: vol.volumeId]
        }
        rtn
    }

    // The clone copies exactly the source's disks; the wizard's id:-1 volumes are the ones to attach afterwards.
    // Volume ids carry no clone-origin, so a count mismatch is only logged rather than resolved by position.
    protected List<Map> cloneAdditionalDisksConfig(List dataDisks, List userAddedVolumes, int sourceDataDiskCount) {
        def expectedNewCount = Math.max(dataDisks.size() - sourceDataDiskCount, 0)
        if (userAddedVolumes.size() != expectedNewCount) {
            log.warn("clone: attaching ${userAddedVolumes.size()} new volume(s) from config, but the clone has ${dataDisks.size()} data disk(s) vs ${sourceDataDiskCount} on the source; source volumes removed or re-sent as new in the clone request are not reflected on the cloned VM")
        }
        def diskCounter = 1 + sourceDataDiskCount
        def rtn = []
        userAddedVolumes.eachWithIndex { sv, index ->
            rtn << [idx: index + 1, diskCounter: diskCounter++, diskSize: sv.maxStorage, busNumber: '0']
        }
        rtn
    }

    private constructCloudInitOptions(Workload container, WorkloadRequest workloadRequest, installAgent, platform, VirtualImage virtualImage, networkConfig, licenses, scvmmOpts, Map cloudConfigSource = null) {
        log.debug("constructCloudInitOptions: ${container}, ${installAgent}, ${platform}")
        def rtn = [:]
        ComputeServer server = container.server
        Cloud zone = server.cloud
        def cloudConfigOpts = context.services.provision.buildCloudConfigOptions(zone, server, installAgent, scvmmOpts)

        // Special handling for install agent on SCVMM (determine if we are installing via cloud init)
        cloudConfigOpts.installAgent = false
        if (installAgent == true) {
            if (zone.agentMode == 'cloudInit' && (platform != 'windows' || scvmmOpts.isSysprep)) {
                cloudConfigOpts.installAgent = true
            }
        }
        rtn.installAgent = installAgent && (cloudConfigOpts.installAgent != true)
        // If cloudConfigOpts.installAgent == true, it means we are installing the agent via cloud config.. so do NOT install is via morpheus
        cloudConfigOpts.licenses = licenses
        // Cloud-config of the workload being provisioned, unless the caller supplies another server's (clone source ISO)
        def source = cloudConfigSource ?: [cloudConfigUser: workloadRequest?.cloudConfigUser, cloudConfigMeta: workloadRequest?.cloudConfigMeta, cloudConfigNetwork: workloadRequest?.cloudConfigNetwork]
        rtn.cloudConfigUser = source.cloudConfigUser ?: null
        rtn.cloudConfigMeta = source.cloudConfigMeta ?: null
        rtn.cloudConfigNetwork = source.cloudConfigNetwork ?: null
        if (cloudConfigOpts.licenseApplied) {
            rtn.licenseApplied = true
        }
        rtn.unattendCustomized = cloudConfigOpts.unattendCustomized
        rtn.cloudConfigUnattend = source.cloudConfigUser
        def isoBuffer = context.services.provision.buildIsoOutputStream(virtualImage.isSysprep, PlatformType.valueOf(platform), rtn.cloudConfigMeta, rtn.cloudConfigUnattend, rtn.cloudConfigNetwork)
        rtn.cloudConfigBytes = isoBuffer
        return rtn
    }

    // The clone source re-runs cloud-init after cloning, so its re-mounted ISO must carry its own identity (as embedded).
    // Core stores each server's first-boot cloud-config; fall back to the clone request if the source has none.
    protected Map cloudConfigSourceForCloneParent(ComputeServer parentServer) {
        if (parentServer?.cloudConfigUser && parentServer?.cloudConfigMeta) {
            return [cloudConfigUser: parentServer.cloudConfigUser, cloudConfigMeta: parentServer.cloudConfigMeta, cloudConfigNetwork: parentServer.cloudConfigNetwork]
        }
        log.warn("clone source ${parentServer?.name} has no stored cloud-config; rebuilding its ISO from the clone request")
        return null
    }

    def getDiskExternalIds(VirtualImage virtualImage, cloud) {
        // The mapping of volumes is off of the VirtualImageLocation
        VirtualImageLocation location = getVirtualImageLocation(virtualImage, cloud)

        def rtn = []
        def rootVolume = location.volumes.find { it.rootVolume }
        rtn << [rootVolume: true, externalId: rootVolume.externalId, idx: 0]
        location.volumes?.eachWithIndex { vol, index ->
            if (!vol.rootVolume) {
                rtn << [rootVolume: false, externalId: vol.externalId, idx: 1 + index]
            }
        }
        rtn
    }

    /**
     * Resolves the pool type code the create-server script keys on (poolType == 'scvmm').
     * The appliance always marshals the leased pool onto the interface as networkPool; network.pool
     * is not reliably populated on the marshalled Network model, so prefer the interface's pool.
     */
    protected void resolveInterfacePoolType(Map networkInterface, String label) {
        if (!networkInterface) {
            return
        }
        def interfacePool = networkInterface.networkPool
        def networkPool = networkInterface.network?.pool
        def poolType = interfacePool?.type?.code ?: networkPool?.type?.code
        def poolId = interfacePool?.id ?: networkPool?.id
        if (!poolType && poolId) {
            // The marshalled pool may not carry its type; the DB record always does.
            try {
                poolType = context.services.network.pool.get(poolId as Long)?.type?.code
            } catch (e) {
                log.warn("resolveInterfacePoolType[${label}]: unable to load pool ${poolId}: ${e.message}")
            }
        }
        networkInterface.poolType = poolType ?: networkInterface.poolType
        log.info("resolveInterfacePoolType[${label}]: name=${networkInterface.name}, doStatic=${networkInterface.doStatic}, " +
                "networkType=${networkInterface.networkType}, network=${networkInterface.network?.id}/${networkInterface.network?.externalId}, " +
                "network.pool=${networkPool?.id}, interface.networkPool=${interfacePool?.id}/${interfacePool?.externalId}, " +
                "ipAddress=${networkInterface.ipAddress}, poolType=${networkInterface.poolType}")
    }

    private setDynamicMemory(Map targetMap, ServicePlan plan) {
        log.debug "setDynamicMemory: ${plan}"
        if (plan) {
            def ranges = plan.getConfigProperty('ranges') ?: [:]
            targetMap.minDynamicMemory = ranges.minMemory ?: null
            targetMap.maxDynamicMemory = ranges.maxMemory ?: null
        }
    }

    private getVirtualImageLocation(VirtualImage virtualImage, Cloud cloud) {
        def location = context.services.virtualImage.location.find(new DataQuery().withFilters(
                new DataFilter('virtualImage.id', virtualImage.id),
                new DataOrFilter(
                        new DataAndFilter(
                                new DataFilter('refType', 'ComputeZone'),
                                new DataFilter('refId', cloud.id)
                        ),
                        new DataAndFilter(
                                new DataFilter('virtualImage.owner.id', cloud.owner.id),
                                new DataFilter('imageRegion', cloud.regionCode)
                        )
                )
        ))
        return location
    }

    /**
     * This method is called after successful completion of runWorkload and provides an opportunity to perform some final
     * actions during the provisioning process. For example, ejected CDs, cleanup actions, etc
     * @param workload the Workload object that has been provisioned
     * @return Response from the API
     */
    @Override
    ServiceResponse finalizeWorkload(Workload workload) {
		def scvmmOpts = getAllScvmmOpts(workload)
		// Fetch the workload again to get the latest configMap with deleteDvdOnComplete
		def fetchedWorkload = context.async.workload.get(workload.id).blockingGet()
		def config = fetchedWorkload.configMap ?: [:]
		// Handle DVD cleanup if needed
		if (config.deleteDvdOnComplete?.removeIsoFromDvd) {
			ejectAndDeleteIso(scvmmOpts, config.deleteDvdOnComplete.deleteIso)
		}
		// Same for the clone source's re-mounted ISO, now that both VMs have booted
		def parentCleanup = config.cloneParentDvdCleanup
		if (parentCleanup?.externalId) {
			try {
				ejectAndDeleteIso(scvmmOpts + [externalId: parentCleanup.externalId], parentCleanup.deleteIso)
				config.remove('cloneParentDvdCleanup')
				fetchedWorkload.setConfigMap(config)
				context.async.workload.save(fetchedWorkload).blockingGet()
			} catch (e) {
				log.warn("finalizeWorkload: clone source DVD/ISO cleanup failed for ${parentCleanup.externalId}: ${e.message}")
			}
		}
		return ServiceResponse.success()
    }

    protected void ejectAndDeleteIso(Map scvmmOpts, isoPath) {
        def ejectResults = apiService.setCdrom(scvmmOpts)
        if (!ejectResults?.success) {
            log.warn("finalizeWorkload: failed to eject DVD on ${scvmmOpts.externalId}: ${ejectResults?.error ?: ejectResults?.msg}")
        }
        if (isoPath) {
            def deleteResults = apiService.deleteIso(scvmmOpts, isoPath.toString())
            if (!deleteResults?.success) {
                log.warn("finalizeWorkload: failed to delete ISO ${isoPath} for ${scvmmOpts.externalId}: ${deleteResults?.error ?: deleteResults?.msg}")
            }
        }
    }

    /**
     * Issues the remote calls necessary top stop a workload element from running.
     * @param workload the Workload we want to shut down
     * @return Response from API
     */
    @Override
    ServiceResponse stopWorkload(Workload workload) {
        def rtn = ServiceResponse.prepare()
        try {
            if (workload.server?.externalId) {
                def scvmmOpts = getAllScvmmOpts(workload)
                def results = apiService.stopServer(scvmmOpts, scvmmOpts.vmId)
                if (results.success == true) {
                    rtn.success = true
                }
            } else {
                rtn.success = false
                rtn.msg = 'vm not found'
            }
        } catch (e) {
            log.error("stopWorkload error: ${e}", e)
            rtn.msg = e.message
        }
        return rtn
    }

    def pickScvmmController(cloud) {
        // Could be using a shared controller
        def sharedControllerId = cloud.getConfigProperty('sharedController')
        def sharedController = sharedControllerId ? context.services.computeServer.get(sharedControllerId?.toLong()) : null
        if (sharedController) {
            return sharedController
        }
        def rtn = context.services.computeServer.find(new DataQuery()
                .withFilter('cloud.id', cloud.id)
                .withFilter('computeServerType.code', 'scvmmController')
                .withJoin('computeServerType'))
        if (rtn == null) {
            //old zone with wrong type
            rtn = context.services.computeServer.find(new DataQuery()
                    .withFilter('cloud.id', cloud.id)
                    .withFilter('computeServerType.code', 'scvmmHypervisor')
                    .withJoin('computeServerType'))
            if (rtn == null)
                rtn = context.services.computeServer.find(new DataQuery()
                        .withFilter('cloud.id', cloud.id)
                        .withFilter('serverType', 'hypervisor'))
            //if we have tye type
            if (rtn) {
                rtn.computeServerType = new ComputeServerType(code: 'scvmmController')
                context.services.computeServer.save(rtn)
            }
        }
        return rtn
    }

    def getContainerRootSize(container) {
        def rtn
        def rootDisk = getContainerRootDisk(container)
        if (rootDisk)
            rtn = rootDisk.maxStorage
        else
            rtn = container.maxStorage ?: container.instance.plan.maxStorage
        return rtn
    }

    def getContainerRootDisk(container) {
        def rtn = container.server?.volumes?.find { it.rootVolume == true }
        return rtn
    }

    def getContainerVolumeSize(container) {
        def rtn = container.maxStorage ?: container.instance.plan.maxStorage
        if (container.server?.volumes?.size() > 0) {
            def newMaxStorage = container.server.volumes.sum { it.maxStorage ?: 0 }
            if (newMaxStorage > rtn)
                rtn = newMaxStorage
        }
        return rtn
    }

    static getContainerDataDiskList(container) {
        def rtn = container.server?.volumes?.findAll { it.rootVolume == false }?.sort { it.id }
        return rtn
    }

    def getScvmmContainerOpts(container) {
        def serverConfig = container.server.getConfigMap()
        def containerConfig = container.getConfigMap()
        def network = context.services.cloud.network.get(containerConfig.networkId?.toLong())
        def serverFolder = "morpheus\\morpheus_server_${container.server.id}"
        def maxMemory = container.maxMemory ?: container.instance.plan.maxMemory
        def maxCpu = container.maxCpu ?: container.instance.plan?.maxCpu ?: 1
        def maxCores = container.maxCores ?: container.instance.plan.maxCores ?: 1
        def maxStorage = getContainerRootSize(container)
        def maxTotalStorage = getContainerVolumeSize(container)
        def dataDisks = getContainerDataDiskList(container)
        def resourcePool = container.server?.resourcePool ? container.server?.resourcePool : null
        def platform = (container.server.serverOs?.platform == 'windows' || container.server.osType == 'windows') ? 'windows' : 'linux'
        return [config                : serverConfig, vmId: container.server.externalId, name: container.server.externalId, server: container.server, serverId: container.server?.id,
                memory                : maxMemory, maxCpu: maxCpu, maxCores: maxCores, serverFolder: serverFolder, hostname: container.hostname,
                network               : network, networkId: network?.id, platform: platform, externalId: container.server.externalId, networkType: containerConfig.networkType,
                containerConfig       : containerConfig, resourcePool: resourcePool?.externalId, hostId: containerConfig.hostId,
                osDiskSize            : maxStorage, maxTotalStorage: maxTotalStorage, dataDisks: dataDisks,
                scvmmCapabilityProfile: (containerConfig.scvmmCapabilityProfile?.toString() != '-1' ? containerConfig.scvmmCapabilityProfile : null),
                accountId             : container.account?.id
        ]
    }

    def getAllScvmmOpts(workload) {
        def controllerNode = pickScvmmController(workload.server.cloud)
        def rtn = apiService.getScvmmCloudOpts(context, workload.server.cloud, controllerNode)
        rtn += apiService.getScvmmControllerOpts(workload.server.cloud, controllerNode)
        rtn += getScvmmContainerOpts(workload)
        return rtn
    }

    /**
     * Re-reads the VM's current placement from SCVMM and, if it moved (or its vmrdp console target is
     * stale), updates {@code parentServer} / {@code consoleHost} and persists the server.
     * Shared by the post-provision placement check and the hypervisor-console connect hook.
     * @return the resolved parent host, or null if SCVMM did not report one we know about
     */
    protected ComputeServer refreshServerPlacement(ComputeServer server, Map scvmmOpts) {
        def serverDetails = apiService.getServerDetails(scvmmOpts, server.externalId)
        def hostId = serverDetails?.server?.HostId
        if (!hostId) {
            log.debug("refreshServerPlacement: SCVMM returned no HostId for ${server.externalId}")
            return null
        }
        def hosts = context.services.computeServer.list(
            new DataQuery()
                .withFilter('cloud.id', server.cloud.id)
                .withFilter('computeServerType.code', 'scvmmHypervisor')
        )
        def parentServer = hosts?.find { it.externalId == hostId }
        if (!parentServer) {
            log.warn("refreshServerPlacement: no synced Hyper-V host with externalId ${hostId} for ${server.name}")
            return null
        }
        // Reload after the remote call so concurrent agent check-in updates are not overwritten
        def latestServer = context.services.computeServer.get(server.id) ?: server
        def save = false
        if (latestServer.parentServer?.id != parentServer.id) {
            latestServer.parentServer = parentServer
            save = true
        }
        if (latestServer.consoleType == 'vmrdp') {
            def consoleHost = MorpheusUtil.getConsoleHost(parentServer)
            if (latestServer.consoleHost != consoleHost) {
                latestServer.consoleHost = consoleHost
                save = true
            }
        }
        if (save) {
            context.services.computeServer.save(latestServer)
        }
        return parentServer
    }

    /**
     * HypervisorConsoleFacet: invoked by core immediately before each hypervisor console connection
     * for a server that already has console settings. Mirrors the embedded SCVMM getVmRdpInfo path so
     * a VM that was live-migrated connects to its current Hyper-V host instead of a stale one.
     */
    @Override
    ServiceResponse updateServerHost(ComputeServer server) {
        log.debug("updateServerHost (console): ${server?.id}")
        try {
            def fetchedServer = context.services.computeServer.get(server.id)
            if (!fetchedServer?.externalId || !fetchedServer.cloud) {
                return ServiceResponse.error("Server ${server?.id} is not bound to an SCVMM VM")
            }
            def parentServer = refreshServerPlacement(fetchedServer, fetchScvmmConnectionDetails(fetchedServer))
            if (!parentServer) {
                return ServiceResponse.error("Unable to resolve the Hyper-V host for ${fetchedServer.name}")
            }
            return ServiceResponse.success([host: MorpheusUtil.getConsoleHost(parentServer)])
        } catch (e) {
            log.error("updateServerHost (console) error: ${e}", e)
            return ServiceResponse.error(e.message)
        }
    }

    /**
     * HypervisorConsoleFacet: invoked by core before a hypervisor console connection when the server has
     * no console settings yet (e.g. brownfield or provisioned before console access was enabled on the
     * cloud). Populates the vmrdp console fields from the current SCVMM placement and cloud credentials.
     */
    @Override
    ServiceResponse enableConsoleAccess(ComputeServer server) {
        log.debug("enableConsoleAccess: ${server?.id}")
        try {
            def fetchedServer = context.services.computeServer.get(server.id)
            if (!fetchedServer?.externalId || !fetchedServer.cloud) {
                return ServiceResponse.error("Server ${server?.id} is not bound to an SCVMM VM")
            }
            Cloud cloud = fetchedServer.cloud
            if (!cloud.getConfigProperty('enableVnc')) {
                return ServiceResponse.error("Hypervisor console is not enabled on cloud ${cloud.name}")
            }
            def parentServer = refreshServerPlacement(fetchedServer, fetchScvmmConnectionDetails(fetchedServer)) ?: fetchedServer.parentServer
            if (!parentServer) {
                return ServiceResponse.error("Unable to resolve the Hyper-V host for ${fetchedServer.name}")
            }
            if (!cloud.accountCredentialLoaded) {
                def credentials = context.services.accountCredential.loadCredentials(cloud)
                cloud.accountCredentialData = credentials?.data
                cloud.accountCredentialLoaded = true
            }
            def latestServer = context.services.computeServer.get(fetchedServer.id) ?: fetchedServer
            latestServer.consoleType = 'vmrdp'
            latestServer.consoleHost = MorpheusUtil.getConsoleHost(parentServer)
            latestServer.consolePort = 2179
            latestServer.consoleUsername = MorpheusUtil.getConsoleUsername(cloud)
            latestServer.consolePassword = MorpheusUtil.getConsolePassword(cloud)
            context.services.computeServer.save(latestServer)
            return ServiceResponse.success([host: latestServer.consoleHost])
        } catch (e) {
            log.error("enableConsoleAccess error: ${e}", e)
            return ServiceResponse.error(e.message)
        }
    }

    /**
     * Issues the remote calls necessary to start a workload element for running.
     * @param workload the Workload we want to start up.
     * @return Response from API
     */
    @Override
    ServiceResponse startWorkload(Workload workload) {
        log.debug("startWorkload: ${workload?.id}")
        def rtn = ServiceResponse.prepare()
        try {
            if (workload.server?.externalId) {
                def scvmmOpts = getAllScvmmOpts(workload)
                def results = apiService.startServer(scvmmOpts, scvmmOpts.vmId)
                if (results.success == true) {
                    rtn.success = true
                }
            } else {
                rtn.success = false
                rtn.msg = 'vm not found'
            }
        } catch (e) {
            log.error("startWorkload error: ${e}", e)
            rtn.msg = e.message
        }
        return rtn
    }

    /**
     * Issues the remote calls to restart a workload element. In some cases this is just a simple alias call to do a stop/start,
     * however, in some cases cloud providers provide a direct restart call which may be preferred for speed.
     * @param workload the Workload we want to restart.
     * @return Response from API
     */
    @Override
    ServiceResponse restartWorkload(Workload workload) {
        // Generally a call to stopWorkLoad() and then startWorkload()
		log.info("Executing restartWorkload, args: [server:${workload.name}]")
		log.debug("Dump of params server: ${workload.dump()}")
		log.info("Executing stopWorkload, args: [server:${workload.name}]")
		def res = stopWorkload(workload)
		if (res.success) {
			log.info("Executing startWorkload, args: [server:${workload.name}]")
			res = startWorkload(workload)
		}
		return res
    }

    /**
     * This is the key method called to destroy / remove a workload. This should make the remote calls necessary to remove any assets
     * associated with the workload.
     * @param workload to remove
     * @param opts map of options
     * @return Response from API
     */
    @Override
    ServiceResponse removeWorkload(Workload workload, Map opts = [:]) {
        log.debug("removeWorkload: opts: ${opts}")
        ServiceResponse response = ServiceResponse.prepare()
        try {
            log.debug("Removing container: ${workload?.dump()}")
            if (workload.server?.externalId) {
                def scvmmOpts = getAllScvmmOpts(workload)
                def deleteResults = apiService.deleteServer(scvmmOpts, scvmmOpts.externalId)
                log.debug "deleteResults: ${deleteResults?.dump()}"
                if (deleteResults.success == true) {
                    response.success = true
                } else {
                    response.msg = 'Failed to remove vm'
                }
            } else {
                response.msg = 'vm not found'
            }
        } catch (e) {
            log.error("removeWorkload error: ${e}", e)
            response.msg = e.message
        }
        return response
    }

    /**
     * Method called after a successful call to runWorkload to obtain the details of the ComputeServer.
	 * Implementations should not return until the server is successfully created in the underlying cloud
	 * or the server fails to create.
     * @param server to check status
     * @return Response from API. The publicIp and privateIp set on the WorkloadResponse will be
	 * utilized to update the ComputeServer
     */
    @Override
    ServiceResponse<ProvisionResponse> getServerDetails(ComputeServer server) {
		def fetchedServer = context.async.computeServer.get(server.id).blockingGet()
		def opts = fetchScvmmConnectionDetails(fetchedServer)
		opts.server = fetchedServer
		opts.waitForIp = true
		def serverDetails = apiService.checkServerReady(opts, fetchedServer.externalId)
		if (serverDetails.success == true) {
			// The agent can check in while checkServerReady polls; saving the pre-poll copy would
			// reset agentInstalled/agentVersion and cause waitForAgentInstall to time out.
			fetchedServer = MorpheusUtil.getMorpheusServer(context, server.id)
			fetchedServer.externalIp = serverDetails.server?.ipAddress
			fetchedServer.powerState = ComputeServer.PowerState.on
			def newIpAddress = serverDetails.server?.ipAddress
			def networkAdapter = findPrimaryNetworkAdapter(serverDetails.server as Map, newIpAddress)
			fetchedServer = applyNetworkIpAndGetServer(fetchedServer, newIpAddress, newIpAddress, 0, networkAdapter, listNetworkAdapters(serverDetails.server as Map))
            def hostOpts = fetchScvmmConnectionDetails(fetchedServer)
            try {
                refreshServerPlacement(fetchedServer, hostOpts)
            } catch (e) {
                log.error("refreshServerPlacement error: ${e}", e)
            }
			return new ServiceResponse<ProvisionResponse>(true, null, null,
					new ProvisionResponse(privateIp: fetchedServer.internalIp, publicIp: fetchedServer.externalIp, success: true))
		} else {
			return new ServiceResponse(success: false, msg: serverDetails.message ?: 'Failed to get server details',
					error: serverDetails.message, data: serverDetails)
		}
    }

	def waitForAgentInstall(ComputeServer server, int maxAttempts = 1800) {
	    def rtn = [success: false]
	    try {
	        int attempts = 0
	        while (attempts < maxAttempts) {
	            def fetchedServer = context.async.computeServer.get(server.id).blockingGet()
	            if (fetchedServer?.agentInstalled) {
	                rtn.success = true
	                break
	            } else {
	                attempts++
	                sleep(1000)
	            }
	        }
	        if (!rtn.success) {
	            rtn.msg = "Timed out waiting for agent connectivity from host. Verify the appliance url configuration is correct."
	        }
	    } catch (e) {
	        log.error("waitForAgentInstall error: ${e}", e)
	    }
	    return rtn
	}

    /**
     * Method called before runWorkload to allow implementers to create resources required before runWorkload is called
     * @param workload that will be provisioned
     * @param opts additional options
     * @return Response from API
     */
    @Override
    ServiceResponse createWorkloadResources(Workload workload, Map opts) {
        return ServiceResponse.success()
    }

    /**
     * Stop the server
     * @param computeServer to stop
     * @return Response from API
     */
    @Override
    ServiceResponse stopServer(ComputeServer computeServer) {
        def rtn = [success: false, msg: null]
        try {
            if (computeServer?.externalId) {
                def scvmmOpts = getAllScvmmServerOpts(computeServer)
                def stopResults = apiService.stopServer(scvmmOpts, scvmmOpts.externalId)
                if (stopResults.success == true) {
                    rtn.success = true
                }
            } else {
                rtn.msg = 'vm not found'
            }
        } catch (e) {
            log.error("stopServer error: ${e}", e)
            rtn.msg = e.message
        }
        return ServiceResponse.create(rtn)
    }

    def getServerRootSize(server) {
        def rtn
        def rootDisk = getServerRootDisk(server)
        if (rootDisk)
            rtn = rootDisk.maxStorage
        else
            rtn = server.maxStorage ?: server.plan.maxStorage
        return rtn
    }

    def getServerRootDisk(server) {
        def rtn = server?.volumes?.find { it.rootVolume == true }
        return rtn
    }

    def getServerVolumeSize(server) {
        def rtn = server.maxStorage ?: server.plan.maxStorage
        if (server?.volumes?.size() > 0) {
            def newMaxStorage = server.volumes.sum { it.maxStorage ?: 0 }
            if (newMaxStorage > rtn)
                rtn = newMaxStorage
        }
        return rtn
    }

    def getServerDataDiskList(server) {
        def rtn = server?.volumes?.findAll { it.rootVolume == false }?.sort { it.id }
        return rtn
    }

    def getScvmmServerOpts(server) {
        def serverName = server.name //cleanName(server.name)
        def serverConfig = server.getConfigMap()
        def maxMemory = server.maxMemory ?: server.plan.maxMemory
        def maxCpu = server.maxCpu ?: server.plan?.maxCpu ?: 1
        def maxCores = server.maxCores ?: server.plan.maxCores ?: 1
        def maxStorage = getServerRootSize(server)
        def maxTotalStorage = getServerVolumeSize(server)
        def dataDisks = getServerDataDiskList(server)
        def network = context.services.cloud.network.get(serverConfig.networkId?.toLong())
        def serverFolder = "morpheus\\morpheus_server_${server.id}"
        return [name     : serverName, vmId: server.externalId, config: serverConfig, server: server, serverId: server.id, memory: maxMemory, osDiskSize: maxStorage, externalId: server.externalId, maxCpu: maxCpu,
                maxCores : maxCores, serverFolder: serverFolder, hostname: server.getExternalHostname(), network: network, networkId: network?.id, maxTotalStorage: maxTotalStorage,
                dataDisks: dataDisks, scvmmCapabilityProfile: serverConfig.scvmmCapabilityProfile?.toString() != '-1' ? serverConfig.scvmmCapabilityProfile : null,
                accountId: server.account?.id]
    }

    def getAllScvmmServerOpts(server) {
        def controllerNode = pickScvmmController(server.cloud)
        def rtn = apiService.getScvmmCloudOpts(context, server.cloud, controllerNode)
        rtn += apiService.getScvmmControllerOpts(server.cloud, controllerNode)
        rtn += getScvmmServerOpts(server)
        return rtn
    }

    /**
     * Start the server
     * @param computeServer to start
     * @return Response from API
     */
    @Override
    ServiceResponse startServer(ComputeServer computeServer) {
        log.debug("startServer: computeServer.id: ${computeServer?.id}")
        def rtn = ServiceResponse.prepare()
        try {
            if (computeServer?.externalId) {
                def scvmmOpts = getAllScvmmServerOpts(computeServer)
                def results = apiService.startServer(scvmmOpts, scvmmOpts.externalId)
                if (results.success == true) {
                    rtn.success = true
                }
            } else {
                rtn.msg = 'externalId not found'
            }
        } catch (e) {
            log.error("startServer error:${e}", e)
        }
        return rtn
    }

    /**
     * Returns the Morpheus Context for interacting with data stored in the Main Morpheus Application
     *
     * @return an implementation of the MorpheusContext for running Future based rxJava queries
     */
    @Override
    MorpheusContext getMorpheus() {
        return this.@context
    }

    /**
     * Returns the instance of the Plugin class that this provider is loaded from
     * @return Plugin class contains references to other providers
     */
    @Override
    Plugin getPlugin() {
        return this.@plugin
    }

    /**
     * A unique shortcode used for referencing the provided provider. Make sure this is going to be unique as any data
     * that is seeded or generated related to this provider will reference it by this code.
     * @return short code string that should be unique across all other plugin implementations.
     */
    @Override
    String getCode() {
        return PROVIDER_CODE
    }

    /**
     * Provides the provider name for reference when adding to the Morpheus Orchestrator
     * NOTE: This may be useful to set as an i18n key for UI reference and localization support.
     *
     * @return either an English name of a Provider or an i18n based key that can be scanned for in a properties file.
     */
    @Override
    String getName() {
        return 'SCVMM'
    }

    @Override
    Boolean hasNetworks() {
        return true
    }

	@Override
	Integer getMaxNetworks() {
		return ScvmmConstants.MAX_NETWORKS
	}

    @Override
    Boolean canReconfigureNetwork() {
        return true
    }

    @Override
    Boolean canAddVolumes() {
        return true
    }

    @Override
    Boolean canCustomizeRootVolume() {
        return true
    }

	@Override
	Boolean canResizeRootVolume() {
		return true
	}

	@Override
	Boolean canCustomizeDataVolumes() {
		return true
	}

	@Override
	Boolean hasDatastores() {
		return true
	}

	/**
	 * Deploying to the cloud/cluster and letting SCVMM pick the volume is supported, so the datastore stays optional
	 * during provisioning (an "Auto" option is offered alongside the datastores).
	 */
	@Override
	Boolean supportsAutoDatastore() {
		return true
	}

	/**
	 * The root volume datastore is selectable for SCVMM; the list is scoped to the selected resource pool by
	 * {@link ScvmmCloudProvider#filterDatastores}.
	 */
	@Override
	Boolean disableRootDatastore() {
		return false
	}

    @Override
    HostType getHostType() {
        return HostType.vm
    }

    @Override
    String serverType() {
        return "vm"
    }

    @Override
    Boolean supportsCustomServicePlans() {
        return true;
    }

    @Override
    Boolean multiTenant() {
        return false
    }

    @Override
    Boolean aclEnabled() {
        return false
    }

    @Override
    Boolean customSupported() {
        return true;
    }

    @Override
    Boolean lvmSupported() {
        return true
    }

    @Override
    String getDeployTargetService() {
        return "vmDeployTargetService"
    }

    @Override
    String getNodeFormat() {
        return "vm"
    }

    @Override
    Boolean hasSecurityGroups() {
        return false
    }

    @Override
    Boolean hasNodeTypes() {
        return true;
    }

    @Override
    String getHostDiskMode() {
        return 'lvm'
    }

    /**
     * For most provision types, a default instance type is created upon plugin registration.  Override this method if
     * you do NOT want to create a default instance type for your provision provider
     * @return defaults to true
     */
    @Override
    Boolean createDefaultInstanceType() {
        return false
    }

    /**
     * Determines if this provision type has ComputeZonePools that can be selected or not.
     * @return Boolean representation of whether or not this provision type has ComputeZonePools
     */
    @Override
    Boolean hasComputeZonePools() {
        return true
    }

    @Override
    ServiceResponse validateHost(ComputeServer server, Map opts = [:]) {
        log.debug("validateHostConfiguration:$opts")
        if (server?.computeServerType?.vmHypervisor == true) {
            return ServiceResponse.success()
        }
        return validateServerConfigOptions(opts)
    }

    protected ServiceResponse validateServerConfigOptions(Map opts = [:]) {
        def rtn = ServiceResponse.success()
        try {
            def validationOpts = getValidateServerConfigOptions(opts)
            def validationResults = apiService.validateServerConfig(validationOpts)
            if (!validationResults.success) {
                log.error("Server config validation failed: ${validationResults.errors}")
                (validationResults.errors ?: []).each { error ->
                    def field = error?.field?.toString() ?: 'general'
                    def msg = error?.msg?.toString() ?: 'Validation failed'
                    rtn.errors[field] = msg
                }
                rtn.success = false
            }
        } catch (e) {
            log.error("error in validateHost:${e.message}", e)
        }
        return rtn
    }

    /**
     * Builds the options map for validating the server config. This is used in both validateHost and runWorkload,
     * so we want to make sure we are checking all possible locations for these values (top level opts, opts.config,
     * and nested config for network interfaces).
     * @param opts the options map that may contain various configurations for the server and network interfaces
     * @return a map of options to be used for validating the server config, including networkId, capability profile
     *         and node count. The virtual image (template) is deliberately not validated, matching embedded SCVMM:
     *         clones of converted-to-managed VMs have no image and core sends template: null for them (MORPH-11751).
     */
    static protected Map getValidateServerConfigOptions(Map opts = [:]) {
        // Check all possible locations for network selection
        Map validationOpts = [
                networkId: opts?.networkInterface?.network?.id ?:
                        opts?.config?.networkInterface?.network?.id ?:
                                opts?.networkInterfaces?.getAt(0)?.network?.id ?:
                                        opts?.config?.scvmmNetworkId,
                networkInterfaces: opts?.networkInterfaces ?: [],
        ]

        // Check all possible locations for capability profile
        if (opts?.config?.containsKey('scvmmCapabilityProfile')) {
            validationOpts.scvmmCapabilityProfile = opts.config.scvmmCapabilityProfile
        } else if (opts?.containsKey('scvmmCapabilityProfile')) {
            validationOpts.scvmmCapabilityProfile = opts.scvmmCapabilityProfile
        }

        // Check all possible locations for node count (for validating cluster configs)
        if (opts?.config?.containsKey('nodeCount')) {
            validationOpts.nodeCount = opts.config.nodeCount
        } else if (opts?.containsKey('nodeCount')) {
            validationOpts.nodeCount = opts.nodeCount
        }

        return validationOpts
    }
    
    protected ComputeServer saveAndGet(ComputeServer server) {
        def saveResult = context.async.computeServer.bulkSave([server]).blockingGet()
        def updatedServer
        if (saveResult.success == true) {
            updatedServer = saveResult.persistedItems.find { it.id == server.id }
        } else {
            updatedServer = saveResult.failedItems.find { it.id == server.id }
            log.warn("Error saving server: ${server?.id}")
        }
        return updatedServer ?: server
    }

    @Override
    ServiceResponse<PrepareHostResponse> prepareHost(ComputeServer server, HostRequest hostRequest, Map opts) {
        log.debug "prepareHost: ${server} ${hostRequest} ${opts}"

        def prepareResponse = new PrepareHostResponse(computeServer: server, disableCloudInit: false, options: [sendIp: true])
        ServiceResponse<PrepareHostResponse> rtn = ServiceResponse.prepare(prepareResponse)
        if(server.sourceImage){
            rtn.success = true
            return rtn
        }

        try {
            VirtualImage virtualImage
            Long computeTypeSetId = server.typeSet?.id
            if (computeTypeSetId) {
                ComputeTypeSet computeTypeSet = morpheus.async.computeTypeSet.get(computeTypeSetId).blockingGet()
                if (computeTypeSet.workloadType) {
                    WorkloadType workloadType = morpheus.async.workloadType.get(computeTypeSet.workloadType.id).blockingGet()
                    virtualImage = workloadType.virtualImage
                }
            }
            if (!virtualImage) {
                rtn.msg = "No virtual image selected"
            } else {
                server.sourceImage = virtualImage
                saveAndGet(server)
                rtn.success = true
            }
        } catch (e) {
            rtn.msg = "Error in prepareHost: ${e}"
            log.error("${rtn.msg}, ${e}", e)

        }
        return rtn
    }

    protected ComputeServer getMorpheusServer(Long id) {
        return context.services.computeServer.find(
                new DataQuery().withFilter("id", id).withJoin("interfaces.network")
        )
    }

    protected ComputeServer saveAndGetMorpheusServer(ComputeServer server, Boolean fullReload = false) {
        def saveResult = context.async.computeServer.bulkSave([server]).blockingGet()
        def updatedServer
        if (saveResult.success == true) {
            if (fullReload) {
                updatedServer = getMorpheusServer(server.id)
            } else {
                updatedServer = saveResult.persistedItems.find { it.id == server.id }
            }
        } else {
            updatedServer = saveResult.failedItems.find { it.id == server.id }
            log.warn("Error saving server: ${server?.id}")
        }
        return updatedServer ?: server
    }

    def getVolumePathForDatastore(Datastore datastore) {
        log.debug "getVolumePathForDatastore: ${datastore}"
        def volumePath
        if (datastore) {
            StorageVolume storageVolume = context.services.storageVolume.find(new DataQuery()
                    .withFilter('datastore.id', datastore.id)
                    .withFilter('volumePath', '!=', null))
            volumePath = storageVolume?.volumePath
        }
        log.debug "volumePath: ${volumePath}"
        return volumePath
    }


    /**
     * A clone inherits the source VM's config-time host, which SCVMM does not rewrite on live migration. If that host
     * is now in maintenance mode, fail early: point the user at the host the source VM migrated to when it is healthy,
     * otherwise report the host as unavailable.
     */
    protected void assertCloneHostEligible(ComputeServer sourceServer, hostId) {
        hostId = hostId && hostId.toString().trim() != '' && hostId.toString() != 'null' ? hostId : null
        ComputeServer pinnedHost = hostId ? context.services.computeServer.get(hostId.toLong()) : null
        if (!HostMaintenanceMode.isInMaintenance(pinnedHost)) {
            return
        }
        ComputeServer sourceHost = sourceServer?.parentServer?.id ? context.services.computeServer.get(sourceServer.parentServer.id) : null
        if (sourceHost && sourceHost.id != pinnedHost.id && !HostMaintenanceMode.isInMaintenance(sourceHost)) {
            throw new Exception("Cannot clone to host ${pinnedHost.name}: it is in maintenance mode. The source VM now runs on " +
                    "${sourceHost.name}; select that host or another host that is not in maintenance mode.")
        }
        throw new Exception("Cannot clone to host ${pinnedHost.name}: it is in maintenance mode. Select a host that is not in maintenance mode.")
    }

    def getHostAndDatastore(Cloud cloud, account, clusterId, hostId, Datastore datastore, datastoreOption, size, siteId = null, maxMemory) {
        log.info "getHostAndDatastore : clusterId: ${clusterId}, hostId: ${hostId}, datastore: ${datastore}, datastoreOption: ${datastoreOption}, size: ${size}, siteId: ${siteId}, maxMemory ${maxMemory}"
        ComputeServer node
        def volumePath
        def highlyAvailable = false
        // An auto-selected datastore may fall back to the next free-space-ordered candidate when the first one has
        // no eligible host (e.g. it is only reachable from hosts in maintenance mode).
        boolean datastoreAutoSelected = (datastore == null)
        List<Datastore> datastoreCandidates = datastore ? [datastore] : []

        // If clusterId (resourcePool) is not specified AND host not specified AND datastore is 'auto',
        // then we are just deploying to the cloud (so... can not select the datastore, nor host)
        clusterId = clusterId && clusterId != 'null' ? clusterId : null
        hostId = hostId && hostId.toString().trim() != '' ? hostId : null
        def zoneHasCloud = cloud.regionCode != null && cloud.regionCode != ''
        if (zoneHasCloud && datastore) {
            throw new Exception(VMM_CLOUD_DATASTORE_NOT_SUPPORTED)
        }
        if (zoneHasCloud && !clusterId && !hostId && !datastore && (datastoreOption in ['auto', 'autoCluster'] || !datastoreOption)) {
            return [node, datastore, volumePath, highlyAvailable]
        }
        // If host specified by the user, then use it
        node = hostId ? context.services.computeServer.get(hostId.toLong()) : null
        // SCVMM rejects a build on a host in maintenance mode, so fail with a clear message instead.
        if (HostMaintenanceMode.isInMaintenance(node)) {
            throw new Exception("Host ${node.name} is not eligible for placement: it is in maintenance mode")
        }
        if (!datastore) {
            def datastoreIds = context.services.resourcePermission.listAccessibleResources(account.id, ResourcePermission.ResourceType.Datastore, siteId, null)
            def hasFilteredDatastores = false
            // If hostId specifed.. gather all the datastoreIds for the host via storagevolumes
            if (hostId) {
                hasFilteredDatastores = true
                def scopedDatastoreIds = context.services.computeServer.list(new DataQuery()
                        .withFilter('hostId', hostId.toLong())
                        .withJoin('volumes.datastore')).collect { it.volumes.collect { it.datastore?.id } }.flatten().unique()
                datastoreIds = scopedDatastoreIds
            }

            def query = new DataQuery()
                    .withFilter('refType', 'ComputeZone')
                    .withFilter('refId', cloud.id)
                    .withFilter('type', 'generic')
                    .withFilter('online', true)
                    .withFilter('active', true)
                    .withFilter('freeSpace', '>', size)
            def dsList
            def dsQuery
            if (hasFilteredDatastores) {
                dsQuery = query.withFilters(
                        new DataFilter('id', 'in', datastoreIds),
                        new DataOrFilter(
                                new DataFilter('visibility', 'public'),
                                new DataFilter('owner.id', account.id)
                        )
                )
            } else {
                dsQuery = query.withFilters(
                        new DataOrFilter(
                                new DataFilter('id', 'in', datastoreIds),
                                new DataOrFilter(
                                        new DataFilter('visibility', 'public'),
                                        new DataFilter('owner.id', account.id)
                                )
                        )
                )
            }
            CloudPool cluster = clusterId ? findClusterPool(cloud, clusterId) : null
            dsList = context.services.cloud.datastore.list(dsQuery.withSort('freeSpace', DataQuery.SortOrder.desc))

            // Restrict to storage the selected cluster can actually place on. zonePool is only read for datastores
            // synced before scoping moved to assignedZonePools.
            if (cluster) {
                dsList = dsList.findAll { ds ->
                    ds.zonePool?.id == cluster.id || ds.assignedZonePools?.any { it.id == cluster.id }
                }
            }

            // Return the first one
            if (dsList.size() > 0) {
                datastore = dsList[0]
                log.info("Selected datastore: ${datastore?.name} (${datastore?.id})")
            } else {
                log.warn("No datastore found with query: ${dsQuery} and cluster: ${clusterId}")
            }
            datastoreCandidates = dsList
        }

        if (!node && datastore) {
            // Pick the host with the most free memory that has the datastore, never one in maintenance mode.
            def candidates = datastoreAutoSelected && datastoreCandidates ? datastoreCandidates : [datastore]
            for (candidate in candidates) {
                def nodes = context.services.computeServer.list(HostMaintenanceMode.excludeHostsInMaintenance(new DataQuery()
                        .withFilter('cloud.id', cloud.id)
                        .withFilter('enabled', true)
                        .withFilter('computeServerType.code', 'scvmmHypervisor')
                        .withFilter('volumes.datastore.id', candidate.id)
                        .withFilter('powerState', ComputeServer.PowerState.on)))
                nodes = nodes.findAll { it.capacityInfo?.maxMemory - it.capacityInfo?.usedMemory > maxMemory }?.sort { -(it.capacityInfo?.maxMemory - it.capacityInfo?.usedMemory) }
                if (nodes) {
                    node = nodes.first()
                    datastore = candidate
                    break
                }
            }
        }

        if (!zoneHasCloud && (!node || !datastore)) {
            // Need a node and a datastore for non-cloud scoped zones
            throw new Exception('Unable to obtain datastore and host for options selected')
        }

        // Get the volumePath (used during provisioning to tell SCVMM where to place the disks)
        volumePath = getVolumePathForDatastore(datastore)

        // Highly Available (in the Failover Cluster Manager) if we are in a cluster and the datastore is cluster storage.
        // Callers with several disks must reconcile the per-disk result through resolveHighlyAvailable.
        log.info("Determining HA: clusterId: ${clusterId}, datastore.externalType: ${datastore?.externalType}, datastore.zonePool: ${datastore?.zonePool}")
        if (clusterId && isClusterStorage(datastore)) {
            highlyAvailable = true
        }

        return [node, datastore, volumePath, highlyAvailable]
    }

    /**
     * SCVMM only accepts a Highly Available VM when every disk lives on storage the whole cluster can reach, and a
     * non-HA VM only when every disk is reachable from the single host it is placed on. Decides the VM-level flag from
     * all resolved disks and rejects combinations SCVMM would fail on with error 10730 rather than letting the
     * placement fail half way through the create script.
     *
     * @param clusterId  the selected resource pool (SCVMM cluster) or null
     * @param datastores the datastore resolved for each disk, root first
     * @param nodes      the host resolved for each disk, root first (entries may be null)
     * @return whether the VM should be created with -HighlyAvailable $true
     */
    protected static boolean resolveHighlyAvailable(clusterId, List<Datastore> datastores, List<ComputeServer> nodes) {
        def placed = datastores?.findAll { it != null } ?: []
        if (!clusterId || !placed) {
            return false
        }
        def clusterStorage = placed.findAll { isClusterStorage(it) }
        def localStorage = placed - clusterStorage
        if (clusterStorage && localStorage) {
            throw new Exception("Disks are split between cluster storage (${clusterStorage*.name.join(', ')}) and host-local storage " +
                    "(${localStorage*.name.join(', ')}). With a resource pool selected, place every disk on Cluster Shared Volumes or " +
                    "cluster file shares for a Highly Available VM, or every disk on the same host's local storage.")
        }
        if (localStorage) {
            def hostIds = nodes?.findAll { it != null }*.id?.unique() ?: []
            if (hostIds.size() > 1) {
                throw new Exception("Host-local disks (${localStorage*.name.join(', ')}) resolved to different hosts " +
                        "(${nodes.findAll { it != null }*.name.unique().join(', ')}). Select a host or datastores that belong to a single host.")
            }
            return false
        }
        return true
    }

    /**
     * Resolves the selected resource pool, which is supplied either as a morpheus id or as the SCVMM cluster id.
     */
    protected CloudPool findClusterPool(Cloud cloud, clusterId) {
        def query = new DataQuery().withFilter('refType', 'ComputeZone').withFilter('refId', cloud.id)
        if (clusterId.toString().isNumber()) {
            query = query.withFilter('id', clusterId.toLong())
        } else {
            query = query.withFilter('externalId', clusterId.toString())
        }
        return context.services.cloud.pool.find(query)
    }

    /**
     * Resolves the SCVMM cluster id of the resource pool selected for a host (e.g. a Docker cluster host). The pool
     * already assigned to the server wins, as in runWorkload; otherwise the wizard value from the server config is
     * used, as in embedded initializeServer: {@code pool-<id>}, a bare morpheus id or the SCVMM cluster id.
     * Pool groups are only honoured once core has picked a pool onto the server.
     * @return the SCVMM cluster id, or null when no resource pool was selected
     */
    protected String resolveHostClusterId(Cloud cloud, ComputeServer server, Map config) {
        CloudPool pool = server?.resourcePool
        if (pool?.externalId) {
            return pool.externalId
        }
        if (pool?.id) {
            def loaded = findClusterPool(cloud, pool.id)
            if (loaded?.externalId) {
                return loaded.externalId
            }
        }
        def value = (config?.resourcePoolId ?: config?.resourcePool)?.toString()?.trim()
        if (value?.startsWith('pool-')) {
            value = value.substring('pool-'.length()).trim()
        }
        if (!value || value == 'null' || value.startsWith('poolGroup-')) {
            return null
        }
        return findClusterPool(cloud, value)?.externalId
    }

    /**
     * Datastore scoping moved to assignedZonePools, so the Cluster Shared Volume marker recorded during sync is what
     * determines HA placement. Datastores not yet re-synced fall back to the legacy "has a zonePool" behaviour.
     */
    protected static boolean isClusteredSharedVolume(Datastore datastore) {
        if (datastore?.externalType) {
            return datastore.externalType == DatastoresSync.EXTERNAL_TYPE_CLUSTERED_SHARED_VOLUME
        }
        return datastore?.zonePool != null
    }

    /**
     * Storage every node of a cluster can place on: Cluster Shared Volumes and SMB file shares registered to the cluster.
     */
    protected static boolean isClusterStorage(Datastore datastore) {
        if (datastore?.externalType == RegisteredStorageFileSharesSync.EXTERNAL_TYPE_CLUSTER_FILE_SHARE) {
            return true
        }
        return isClusteredSharedVolume(datastore)
    }

    def loadDatastoreForVolume(Cloud cloud, hostVolumeId = null, fileShareId = null, partitionUniqueId = null) {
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

    @Override
    ServiceResponse<ProvisionResponse> runHost(ComputeServer server, HostRequest hostRequest, Map opts) {
        log.debug("runHost: ${server} ${hostRequest} ${opts}")
        ProvisionResponse provisionResponse = new ProvisionResponse()
        try {
            def config = server.getConfigMap()
            Cloud cloud = server.cloud
            def account = server.account
            def layout = server.layout
            def typeSet = server.typeSet
            def controllerNode = pickScvmmController(cloud)
            def scvmmOpts = apiService.getScvmmCloudOpts(context, cloud, controllerNode)
            scvmmOpts.controllerServerId = controllerNode.id
            scvmmOpts.creatingDockerHost = true
            scvmmOpts.name = server.name

            def imageType = config.templateTypeSelect ?: 'default'
            def virtualImage
            def clusterId = resolveHostClusterId(cloud, server, config)
            log.info("runHost: server.resourcePool: ${server.resourcePool?.id} config.resourcePoolId: ${config.resourcePoolId} config.resourcePool: ${config.resourcePool} -> clusterId: ${clusterId}")

            // host, datastore configuration
            ComputeServer node
            Datastore datastore
            def volumePath, nodeId, highlyAvailable
            def storageVolumes = server.volumes
            def rootVolume = getServerRootDisk(server)
            def maxStorage = getServerRootSize(server)
            def maxMemory = server.maxMemory ?: server.plan.maxMemory
            (node, datastore, volumePath, highlyAvailable) = getHostAndDatastore(cloud, account, clusterId, config.hostId, rootVolume?.datastore, rootVolume?.datastoreOption, maxStorage, server.provisionSiteId, maxMemory)
            nodeId = node?.id
            scvmmOpts.datastoreId = datastore?.externalId
            scvmmOpts.hostExternalId = node?.externalId
            scvmmOpts.volumePath = volumePath

            if (rootVolume) {
                rootVolume.datastore = datastore
                context.services.storageVolume.save(rootVolume)
            }

            List<Datastore> volumeDatastores = [datastore]
            List<ComputeServer> volumeNodes = [node]
            storageVolumes?.each { vol ->
                if (!vol.rootVolume) {
                    def tmpNode, tmpDatastore, tmpVolumePath, tmpHighlyAvailable
                    (tmpNode, tmpDatastore, tmpVolumePath, tmpHighlyAvailable) = getHostAndDatastore(cloud, account, clusterId, config.hostId ?: nodeId, vol?.datastore, vol?.datastoreOption, maxStorage, server.provisionSiteId, maxMemory)
                    volumeDatastores << tmpDatastore
                    volumeNodes << tmpNode
                    vol.datastore = tmpDatastore
                    context.services.storageVolume.save(vol)
                }
            }
            scvmmOpts.highlyAvailable = resolveHighlyAvailable(clusterId, volumeDatastores, volumeNodes)

            scvmmOpts += apiService.getScvmmControllerOpts(cloud, controllerNode)
            def imageId = null
            if (layout && typeSet) {
                virtualImage = typeSet.workloadType.virtualImage
                imageId = virtualImage.externalId
            } else if (imageType == 'custom' && config.template) {
                def virtualImageId = config.template?.toLong()
                virtualImage = context.services.virtualImage.get(virtualImageId)
                imageId = virtualImage.externalId
            } else {
                virtualImage = new VirtualImage(code: 'hyperv.image.morpheus.ubuntu.22.04.20260824.amd64')
                //better this later
            }

            log.debug("runHost virtual image: name=${virtualImage?.name} (${virtualImage?.id}), " +
                    "code=${virtualImage?.code}, remotePath=${virtualImage?.remotePath}, imageId=${imageId}")

            if (!imageId) { //If its userUploaded and still needs uploaded
                def cloudFiles = context.async.virtualImage.getVirtualImageFiles(virtualImage).blockingGet()
		def imageFile = cloudFiles?.find { cloudFile -> cloudFile.name.toLowerCase().endsWith(".vhd") || cloudFile.name.toLowerCase().endsWith(".vhdx") || cloudFile.name.toLowerCase().endsWith(".vmdk") || cloudFile.name.toLowerCase().endsWith(".vhd.tar.gz") }

                def containerImage = [
                        name          : virtualImage.name,
                        minDisk       : 5,
                        minRam        : 512l * ComputeUtility.ONE_MEGABYTE,
                        virtualImageId: virtualImage.id,
                        tags          : 'morpheus, ubuntu',
                        imageType     : virtualImage.imageType,
                        containerType : 'vhd',
                        imageFile     : imageFile,
                        cloudFiles    : cloudFiles,
                ]

                scvmmOpts.image = containerImage
                scvmmOpts.userId = server.createdBy?.id
                log.debug("scvmmOpts: {}", scvmmOpts)

                def imageResults = apiService.insertContainerImage(scvmmOpts)
                if (imageResults.success == true) {
                    imageId = imageResults.imageId
                }
            }

            if (imageId) {
				virtualImage = context.async.virtualImage.get(virtualImage.id).blockingGet()
                server.sourceImage = virtualImage
                server.externalId = scvmmOpts.name
                server.serverOs = server.serverOs ?: virtualImage.osType
				def osplatform = virtualImage?.osType?.platform?.toString()?.toLowerCase() ?: virtualImage?.platform?.toString()?.toLowerCase()
				server.osType = ['windows', 'osx'].contains(osplatform) ? osplatform : 'linux'
				server.parentServer = node
                scvmmOpts.secureBoot = virtualImage?.uefi ?: false
                scvmmOpts.imageId = imageId
                scvmmOpts.scvmmGeneration = virtualImage?.getConfigProperty('generation') ?: 'generation1'
                scvmmOpts.diskMap = context.services.virtualImage.getImageDiskMap(virtualImage)
                server = saveAndGetMorpheusServer(server, true)
                scvmmOpts += getScvmmServerOpts(server)

                scvmmOpts.networkConfig = hostRequest.networkConfiguration
                scvmmOpts.cloudConfigUser = hostRequest.cloudConfigUser
                scvmmOpts.cloudConfigMeta = hostRequest.cloudConfigMeta
                scvmmOpts.cloudConfigNetwork = hostRequest.cloudConfigNetwork
                scvmmOpts.isSysprep = virtualImage?.isSysprep

                def isoBuffer = context.services.provision.buildIsoOutputStream(
                        scvmmOpts.isSysprep, PlatformType.valueOf(server.osType), scvmmOpts.cloudConfigMeta, scvmmOpts.cloudConfigUser, scvmmOpts.cloudConfigNetwork)

                scvmmOpts.cloudConfigBytes = isoBuffer
                server.cloudConfigUser = scvmmOpts.cloudConfigUser
                server.cloudConfigMeta = scvmmOpts.cloudConfigMeta
                server.cloudConfigNetwork = scvmmOpts.cloudConfigNetwork

                //save the server
                server = saveAndGetMorpheusServer(server, true)
                log.debug("create server:${scvmmOpts}")

                //create it in scvmm
                def createResults = apiService.createServer(scvmmOpts)
                log.debug "create server results:${createResults}"
                if (createResults.success == true) {
                    def instance = createResults.server
                    if (instance) {
                        node = context.services.computeServer.get(nodeId)
                        def serverDisks = createResults.server.disks
                        if (serverDisks) {
                            storageVolumes = server.volumes
                            rootVolume = storageVolumes.find { it.rootVolume == true }
                            rootVolume.externalId = serverDisks.diskMetaData[serverDisks.osDisk?.externalId]?.VhdID
                            // Fix up the externalId.. initially set to the VirtualDiskDrive ID.. now setting to VirtualHardDisk ID
                            rootVolume.datastore = loadDatastoreForVolume(cloud, serverDisks.diskMetaData[rootVolume.externalId]?.HostVolumeId, serverDisks.diskMetaData[rootVolume.externalId]?.FileShareId, serverDisks.diskMetaData[rootVolume.externalId]?.PartitionUniqueId) ?: rootVolume.datastore
                            // Sync the volume changes to the Morpheus DB
                            log.debug("Root volume updated: " +
                                    "name=${rootVolume.name} (${rootVolume.id}), " +
                                    "externalId=${rootVolume.externalId}, " +
                                    "datastore=${rootVolume.datastore?.name}")
                            context.services.storageVolume.save(rootVolume)
                            storageVolumes.each { storageVolume ->
                                def dataDisk = serverDisks.dataDisks.find { it.id == storageVolume.id }
                                if (dataDisk) {
                                    def newExternalId = serverDisks.diskMetaData[dataDisk.externalId]?.VhdID
                                    if (newExternalId) {
                                        storageVolume.externalId = newExternalId
                                    }

                                    // Ensure the datastore is set
                                    storageVolume.datastore = loadDatastoreForVolume(cloud, serverDisks.diskMetaData[storageVolume.externalId]?.HostVolumeId, serverDisks.diskMetaData[storageVolume.externalId]?.FileShareId, serverDisks.diskMetaData[storageVolume.externalId]?.PartitionUniqueId) ?: storageVolume.datastore
                                    // Sync the volume changes to the Morpheus DB
                                    log.debug("Data volume updated: " +
                                            "name=${storageVolume.name} (${storageVolume.id}), " +
                                            "externalId=${storageVolume.externalId}, " +
                                            "datastore=${storageVolume.datastore?.name}")
                                    context.services.storageVolume.save(storageVolume)
                                }
                            }
                        }

						server.externalId = instance.id
						server.parentServer = node
						server.osDevice = '/dev/sda'
						server.dataDevice = '/dev/sda'
						server.managed = true
						server.capacityInfo = new ComputeCapacityInfo(maxCores: scvmmOpts.maxCores, maxMemory: scvmmOpts.memory, maxStorage: scvmmOpts.maxTotalStorage)
						server.status = 'provisioned'
						context.async.computeServer.save(server).blockingGet()

						// start it
						log.info("Starting Server  ${scvmmOpts.name}")
						apiService.startServer(scvmmOpts, scvmmOpts.externalId)
						provisionResponse.success = true
						log.debug("provisionResponse.success: ${provisionResponse.success}")
                    } else {
                        //no reservation
                        server.statusMessage = 'Error loading created server'
                    }
                } else {
                    if (createResults.server?.id) {
                        // we did create a vm though so we need to bind it to the server
                        server.externalId = createResults.server.id
                        context.async.computeServer.save(server).blockingGet()
                    }
                    server.statusMessage = 'Error creating server'
                    //tell someone :)
                }
            } else {
                server.statusMessage = 'Error creating server'
            }
            if (provisionResponse.success != true) {
                return new ServiceResponse(success: false, msg: provisionResponse.message ?: 'vm config error', error: provisionResponse.message, data: provisionResponse)
            } else {
                return new ServiceResponse<ProvisionResponse>(success: true, data: provisionResponse)
            }

        } catch (Exception e) {
            log.error("Error in runHost method: ${e.message}", e)
            provisionResponse.setError(e.message)
            return new ServiceResponse(success: false, msg: e.message, error: e.message, data: provisionResponse)
        }
    }

    private saveAndGetNetworkInterface(ComputeServer server, privateIp, publicIp, index, Map networkAdapter, List<Map> allAdapters = null) {
        log.debug("applyComputeServerNetworkIp: ${privateIp}, adapter: ${networkAdapter?.ID}")
		def rtn = [:]
        ComputeServerInterface netInterface
        def macAddress = networkAdapter?.MacAddress
        def adapterExternalId = networkAdapter?.ID
        if (privateIp) {
            privateIp = privateIp?.toString().contains("\n") ? privateIp.toString().replace("\n", "") : privateIp.toString()
            def newInterface = false
            server.internalIp = privateIp
            server.sshHost = privateIp
            if (macAddress) {
                server.macAddress = macAddress
            }
            log.debug("Setting private ip on server:${server.sshHost}")
            // the server IP may come from another adapter when slot 0 has no address yet; it must not be stamped on
            // (or used to pick) the interface bound to this adapter. An IP the adapter itself reports always counts
            // as its own, even when another adapter on a separate network reports the same address.
            boolean ipOnOtherAdapter = networkAdapter != null && !adapterAddresses(networkAdapter).contains(privateIp) &&
                    (allAdapters ?: []).any { other -> other && other.ID != adapterExternalId && adapterAddresses(other).contains(privateIp) }
            netInterface = findInterfaceForAdapter(server.interfaces, networkAdapter, ipOnOtherAdapter ? null : privateIp, index as Integer, allAdapters)
            if (netInterface == null) {
                def interfaceName = server.sourceImage?.interfaceName ?: 'eth0'
                netInterface = new ComputeServerInterface(
                        name: interfaceName,
                        primaryInterface: adapterRank(networkAdapter, allAdapters) == 0,
                        displayOrder: (server.interfaces?.size() ?: 0) + 1
                )
                newInterface = true
            }
            if (!ipOnOtherAdapter) {
                setInterfaceIpv4(netInterface, privateIp)
            }
            if (publicIp) {
                publicIp = publicIp?.toString().contains("\n") ? publicIp.toString().replace("\n", "") : publicIp.toString()
                if (!ipOnOtherAdapter) {
                    netInterface.publicIpAddress = publicIp
                }
                server.externalIp = publicIp
            }
            // Bind the interface to the SCVMM adapter so VirtualMachineSync matches it by externalId
            if (adapterExternalId) {
                netInterface.externalId = adapterExternalId
            }
            if (macAddress) {
                netInterface.macAddress = macAddress
            }
            if (networkAdapter?.VLanID != null) {
                netInterface.vlanId = networkAdapter.VLanID.toString()
            }
            if (newInterface == true)
                context.async.computeServer.computeServerInterface.create([netInterface], server).blockingGet()
            else
                context.async.computeServer.computeServerInterface.save([netInterface]).blockingGet()
        }
        def savedServer = MorpheusUtil.saveAndGetMorpheusServer(context, server, true)
		rtn.netInterface = netInterface
		rtn.server = savedServer
        return rtn
    }

	/**
	 * Picks the interface row an SCVMM adapter belongs to: the row already bound to the adapter ID, then a row
	 * whose address is one of the adapter's (or the given IP), then - for the primary adapter only - the primary
	 * row, otherwise the row with the same rank by displayOrder as the adapter has by SlotId. Ranks are used
	 * instead of raw slot numbers because both slot IDs and display orders can have gaps after a NIC is removed;
	 * the positional match is only made when there are as many rows as adapters. Rows bound to another reported
	 * adapter are never taken.
	 */
	protected static ComputeServerInterface findInterfaceForAdapter(List<ComputeServerInterface> interfaces, Map networkAdapter, String ip, Integer index, List<Map> allAdapters = null) {
		List<ComputeServerInterface> rows = (interfaces ?: []).findAll { it } as List<ComputeServerInterface>
		if (!rows) {
			return null
		}
		def adapterId = networkAdapter?.ID
		if (adapterId) {
			def bound = rows.find { it.externalId == adapterId }
			if (bound) {
				return bound
			}
		}
		Set<String> otherAdapterIds = (allAdapters ?: []).findAll { it?.ID && it.ID != adapterId }.collect { it.ID.toString() } as Set
		List<ComputeServerInterface> free = rows.findAll { !(it.externalId && otherAdapterIds.contains(it.externalId)) }

		Set<String> ips = (networkAdapter ? adapterAddresses(networkAdapter) : []) as Set
		if (ip) {
			ips << ip
		}
		if (ips) {
			def byIp = free.find { row ->
				(row.addresses?.collect { it.address } ?: []).findAll { it }.any { ips.contains(it) }
			}
			if (byIp) {
				return byIp
			}
		}

		int rank = adapterRank(networkAdapter, allAdapters)
		if (rank == 0) {
			int position = index ?: 0
			return (position == 0 ? free.find { it.primaryInterface == true } : null) ?:
					free.find { it.displayOrder == position } ?:
					(rows.size() > position && free.contains(rows[position]) ? rows[position] : null)
		}
		if (rank > 0 && rows.size() == allAdapters.size()) {
			def candidate = rows.sort(false) { it.displayOrder ?: 0 }[rank]
			return free.contains(candidate) ? candidate : null
		}
		return null
	}

	/**
	 * Position of the adapter among the reported adapters ordered by SlotId; 0 means it backs the primary
	 * interface. An adapter without a slot, or a call without the adapter list, is treated as primary.
	 * Returns -1 when the adapter is not in the list.
	 */
	protected static int adapterRank(Map networkAdapter, List<Map> allAdapters) {
		if (networkAdapter == null || networkAdapter.SlotId == null || !allAdapters) {
			return 0
		}
		List<Map> ordered = allAdapters.findAll { it?.SlotId != null }.sort(false) { it.SlotId as Integer }
		return ordered.findIndexOf { it.ID == networkAdapter.ID }
	}

	/** Records the IPv4 address on the interface's address list, replacing an existing IPv4 entry. */
	private static void setInterfaceIpv4(ComputeServerInterface iface, String ip) {
		List<NetAddress> addresses = (iface.addresses ?: []) as List<NetAddress>
		NetAddress ipv4 = addresses.find { it.type == NetAddress.AddressType.IPV4 }
		if (ipv4) {
			ipv4.address = ip
		} else {
			addresses << new NetAddress(type: NetAddress.AddressType.IPV4, address: ip)
		}
		iface.addresses = addresses
	}

	private static List<String> adapterAddresses(Map adapter) {
		ScvmmApiService.normalizeAddresses(adapter?.IPv4Addresses) + ScvmmApiService.normalizeAddresses(adapter?.IPv6Addresses)
	}

	/** The adapters reported by getServerDetails. */
	protected static List<Map> listNetworkAdapters(Map serverDetail) {
		List<Map> adapters = serverDetail?.NetworkAdapters ?: []
		return adapters.findAll { it }
	}

	private applyNetworkIpAndGetServer(ComputeServer server, privateIp, publicIp, index, Map networkAdapter, List<Map> allAdapters = null) {
		return saveAndGetNetworkInterface(server, privateIp, publicIp, index, networkAdapter, allAdapters).server
	}

	/**
	 * Picks the SCVMM network adapter that backs the primary interface: the SlotId 0 adapter, then the adapter
	 * holding the detected IP, then the first enabled adapter. A pool or static IP on a secondary NIC is often
	 * reported before the DHCP lease on slot 0, so the IP alone must not decide which adapter is primary.
	 */
	protected static Map findPrimaryNetworkAdapter(Map serverDetail, ipAddress) {
		List<Map> adapters = listNetworkAdapters(serverDetail)
		if (!adapters) {
			return null
		}
		def slot0 = adapters.find { it.SlotId == 0 }
		if (slot0) {
			return slot0
		}
		def ip = ipAddress?.toString()?.trim()
		def byIp = ip ? adapters.find { adapter -> adapterAddresses(adapter).contains(ip) } : null
		return byIp ?: adapters.first()
	}

    @Override
    ServiceResponse<ProvisionResponse> waitForHost(ComputeServer server) {
        log.debug("waitForHost: ${server}")
        def provisionResponse = new ProvisionResponse()
        ServiceResponse<ProvisionResponse> rtn = ServiceResponse.prepare(provisionResponse)
        try {
			def fetchedServer = context.async.computeServer.get(server.id).blockingGet()
			LinkedHashMap<String, Object> scvmmOpts = fetchScvmmConnectionDetails(fetchedServer)
            def serverDetail = apiService.checkServerReady(scvmmOpts, fetchedServer.externalId)
            if (serverDetail.success == true) {
				def agentWait = waitForAgentInstall(fetchedServer)
				if (agentWait.success) {
					fetchedServer = context.async.computeServer.get(server.id).blockingGet()
				}
                provisionResponse.privateIp = serverDetail.server.ipAddress
                provisionResponse.publicIp = serverDetail.server.ipAddress
                provisionResponse.externalId = fetchedServer.externalId
                def finalizeResults = finalizeHost(fetchedServer)
                if (finalizeResults.success == true) {
                    provisionResponse.success = true
                    rtn.success = true
                }
            }
        } catch (e) {
            log.error("Error waitForHost: ${e.message}", e)
            rtn.success = false
            rtn.msg = "Error in waiting for Host: ${e}"
        }
        return rtn
    }

	protected LinkedHashMap<String, Object> fetchScvmmConnectionDetails(ComputeServer server) {
		def node = pickScvmmController(server.cloud)
		def scvmmOpts = apiService.getScvmmCloudOpts(context, server.cloud, node)
		scvmmOpts += apiService.getScvmmControllerOpts(server.cloud, node)
		scvmmOpts += getScvmmServerOpts(server)
		scvmmOpts
	}

    @Override
    ServiceResponse finalizeHost(ComputeServer server) {
        ServiceResponse rtn = ServiceResponse.prepare()
        log.debug("finalizeHost: ${server?.id}")
        try {
			def fetchedServer = context.async.computeServer.get(server.id).blockingGet()
			LinkedHashMap<String, Object> scvmmOpts = fetchScvmmConnectionDetails(fetchedServer)
            def serverDetail = apiService.checkServerReady(scvmmOpts, fetchedServer.externalId)
            if (serverDetail.success == true) {
				def agentWait = waitForAgentInstall(fetchedServer)
				if (agentWait.success) {
					fetchedServer = context.async.computeServer.get(server.id).blockingGet()
				}
				def newIpAddress = serverDetail.server?.ipAddress
				def networkAdapter = findPrimaryNetworkAdapter(serverDetail.server as Map, newIpAddress)
				def savedServer = applyNetworkIpAndGetServer(fetchedServer, newIpAddress, newIpAddress, 0, networkAdapter, listNetworkAdapters(serverDetail.server as Map))
                context.async.computeServer.save(savedServer).blockingGet()
                rtn.success = true
            }
        } catch (e) {
            rtn.success = false
            rtn.msg = "Error in finalizing server: ${e.message}"
            log.error("Error in finalizeHost: ${e.message}", e)
        }
        return rtn
    }

    /**
     * Request to scale the size of the Workload. Most likely, the implementation will follow that of resizeServer
     * as the Workload usually references a ComputeServer. It is up to implementations to create the volumes, set the memory, etc
     * on the underlying ComputeServer in the cloud environment. In addition, implementations of this method should
     * add, remove, and update the StorageVolumes, StorageControllers, ComputeServerInterface in the cloud environment with the requested attributes
     * and then save these attributes on the models in Morpheus. This requires adding, removing, and saving the various
     * models to the ComputeServer using the appropriate contexts. The ServicePlan, memory, cores, coresPerSocket, maxStorage values
     * defined on ResizeRequest will be set on the Workload and ComputeServer upon return of a successful ServiceResponse
     * @param instance to resize
     * @param workload to resize
     * @param resizeRequest the resize requested parameters
     * @param opts additional options
     * @return Response from API
     */
    @Override
    ServiceResponse resizeWorkload(Instance instance, Workload workload, ResizeRequest resizeRequest, Map opts) {
        log.info("resizeWorkload calling resizeWorkloadAndServer")
        return resizeWorkloadAndServer(workload, null, resizeRequest, opts, true)
    }

    @Override
    ServiceResponse resizeServer(ComputeServer server, ResizeRequest resizeRequest, Map opts) {
        log.info("resizeServer calling resizeWorkloadAndServer")
        return resizeWorkloadAndServer(null, server, resizeRequest, opts, false)
    }

    private ServiceResponse resizeWorkloadAndServer(Workload workload, ComputeServer server, ResizeRequest resizeRequest, Map opts, Boolean isWorkload) {
        log.debug("resizeWorkloadAndServer workload.id: ${workload?.id} - opts: ${opts}")

        ServiceResponse rtn = ServiceResponse.success()
        ComputeServer computeServer = isWorkload ? getMorpheusServer(workload.server?.id) : getMorpheusServer(server.id)
        try {
            computeServer.status = 'resizing'
            computeServer = saveAndGet(computeServer)
            def vmId = computeServer.externalId
            def scvmmOpts = isWorkload ? getAllScvmmOpts(workload) : getAllScvmmServerOpts(computeServer)

            // Memory and core changes
            def resizeConfig = isWorkload ?
                    getResizeConfig(workload, null, workload.instance.plan, opts, resizeRequest) :
                    getResizeConfig(null, computeServer, computeServer.plan, opts, resizeRequest)
            log.debug("resizeConfig: ${resizeConfig}")
            def requestedMemory = resizeConfig.requestedMemory
            def requestedCores = resizeConfig.requestedCores
            def neededMemory = resizeConfig.neededMemory
            def neededCores = resizeConfig.neededCores
            def minDynamicMemory = resizeConfig.minDynamicMemory
            def maxDynamicMemory = resizeConfig.maxDynamicMemory
            def stopRequired = !resizeConfig.hotResize

            // Only stop if needed
            def stopResults
            if (stopRequired) {
                stopResults = isWorkload ? stopWorkload(workload) : stopServer(computeServer)
            }
            log.debug("stopResults?.success: ${stopResults?.success}")
            if (!stopRequired || stopResults?.success == true) {
                if (neededMemory != 0 || neededCores != 0 || minDynamicMemory || maxDynamicMemory) {
                    def resizeResults = apiService.updateServer(scvmmOpts, vmId, [maxMemory: requestedMemory, maxCores: requestedCores, minDynamicMemory: minDynamicMemory, maxDynamicMemory: maxDynamicMemory])
                    log.debug("resize results: ${resizeResults}")
                    if (resizeResults.success == true) {
                        computeServer.setConfigProperty('maxMemory', requestedMemory)
                        computeServer.setConfigProperty('maxCores', (requestedCores ?: 1))
                        computeServer.maxCores = (requestedCores ?: 1).toLong()
                        computeServer.maxMemory = requestedMemory.toLong()
                        computeServer = saveAndGet(computeServer)
                        if(isWorkload) {
                            workload.setConfigProperty('maxMemory', requestedMemory)
                            workload.maxMemory = requestedMemory.toLong()
                            workload.setConfigProperty('maxCores', (requestedCores ?: 1))
                            workload.maxCores = (requestedCores ?: 1).toLong()
                            workload = context.services.workload.save(workload)
							workload.server = computeServer
                        }
                    } else {
                        rtn.error = resizeResults.error ?: 'Failed to resize container'
                    }
                }
                // Handle all the volumes
                if (opts.volumes && !rtn.error) {
                    def diskCounter = computeServer.volumes?.size()
                    resizeRequest.volumesUpdate?.each { volumeUpdate ->
                        log.debug("resizing vm storage: count: ${diskCounter} ${volumeUpdate}")
                        StorageVolume existing = volumeUpdate.existingModel
                        Map updateProps = volumeUpdate.updateProps
                        //existing disk - resize it
                        if (updateProps.maxStorage > existing.maxStorage) {
                            def volumeId = existing.externalId
			    def diskSize = ComputeUtility.parseGigabytesToBytes(updateProps.size?.toLong())
                            def resizeResults = apiService.resizeDisk(scvmmOpts, volumeId, diskSize)
                            if (resizeResults.success == true) {
                                def existingVolume = context.services.storageVolume.get(existing.id)
                                existingVolume.maxStorage = diskSize
                                context.services.storageVolume.save(existingVolume)
                            } else {
                                log.error "Error in resizing volume: ${resizeResults}"
                                rtn.error = resizeResults.error ?: "Error in resizing volume"
                            }
                        }
                    }
                    // new disk add it
                    resizeRequest.volumesAdd.each { volumeAdd ->
                        def diskSize = ComputeUtility.parseGigabytesToBytes(volumeAdd.size?.toLong())  / ComputeUtility.ONE_MEGABYTE
                        def busNumber = '0'
                        def volumePath = getVolumePathForDatastore(volumeAdd.datastore)
						//Create the new diskSpec
						def diskSpec = [
								vhdName: "data-${UUID.randomUUID().toString()}",
								vhdType: null,  //Use Default as determined from existing VM
								vhdFormat: null, //Use Default  as determined from existing VM
								vhdPath: null, // Place with the VM?? or should this be volumePath?
								sizeMb: diskSize
						]
						log.info("resizeContainer - volumePath: ${volumePath} - diskSpec: ${diskSpec}")
                        // Build the model first so invalid input fails before a disk is created in SCVMM
                        def newVolume = buildStorageVolume(computeServer, volumeAdd, diskCounter)
						def diskResults = apiService.createAndAttachDisk(scvmmOpts, diskSpec, true)
						log.info("create disk: ${diskResults.success}")
                        if (diskResults.success == true) {
                            if (volumePath) {
                                newVolume.volumePath = volumePath
                            }
							//internalId can now be set to the location of the VirtualHardDisk (VhdLocation)
							newVolume.internalId = diskResults.disk.VhdLocation
                            newVolume.maxStorage = volumeAdd.size.toInteger() * ComputeUtility.ONE_GIGABYTE
                            newVolume.externalId = diskResults.disk.VhdID

                            def updatedDatastore = loadDatastoreForVolume(computeServer.cloud, diskResults.disk.HostVolumeId, diskResults.disk.FileShareId, diskResults.disk.PartitionUniqueId) ?: null
                            if (updatedDatastore && newVolume.datastore != updatedDatastore) {
                                newVolume.datastore = updatedDatastore
                            }
                            // Ensure removable is set correctly for new volumes (should be true for non-root volumes)
                            newVolume.removable = newVolume.rootVolume != true
                            context.async.storageVolume.create([newVolume], computeServer).blockingGet()
                            computeServer = getMorpheusServer(computeServer.id)
                            diskCounter++
                        } else {
                            log.error "Error in creating the volume: ${diskResults}"
                            rtn.error = "Error in creating the volume"
                        }
                    }
                    // Delete any removed volumes
                    resizeRequest.volumesDelete.each { volume ->
                        log.debug "Deleting volume : ${volume.externalId}"
                        def detachResults = apiService.removeDisk(scvmmOpts, volume.externalId)
                        log.debug("detachResults.success: ${detachResults.data}")
                        if (detachResults.success == true) {
                            context.async.storageVolume.remove([volume], computeServer, true).blockingGet()
                            computeServer = getMorpheusServer(computeServer.id)
                        }
                    }
                }
                // Handle network interface add / reassignment / removal
                if ((resizeRequest.interfacesDelete || resizeRequest.interfacesUpdate || resizeRequest.interfacesAdd) && !rtn.error) {
                    def interfaceResults = reconfigureResizedInterfaces(computeServer, scvmmOpts, vmId, resizeRequest)
                    if (!interfaceResults.success) {
                        rtn.error = interfaceResults.error ?: 'Failed to reconfigure network interfaces'
                    }
                }
                computeServer = getMorpheusServer(computeServer.id)
                rtn.success = !rtn.error
            } else {
                rtn.success = false
                rtn.error = 'Server never stopped so resize could not be performed'
            }
            computeServer.status = 'provisioned'
            computeServer = saveAndGet(computeServer)
            if (stopRequired) {
                def startResults = isWorkload ? startWorkload(workload) : startServer(computeServer)
            }
            if (rtn.error) {
                log.error("resizeWorkloadAndServer - resize failed: ${rtn.error}")
                rtn.success = false
                rtn.msg = rtn.error
            } else {
                rtn.success = true
            }
        } catch (e) {
            def resizeError = isWorkload ? "Unable to resize workload: ${e.message}" : "Unable to resize server: ${e.message}"
            log.error(resizeError, e)
            computeServer.status = 'provisioned'
            computeServer.statusMessage = resizeError
            computeServer = saveAndGet(computeServer)
            rtn.setError("${e}")
        }
        return rtn
    }

    /**
     * Applies all NIC changes requested by a reconfigure/resize: removals first (to free adapter slots),
     * then network reassignments, then additions. Processing stops at the first failure.
     * @return success when every requested NIC change was applied, otherwise an error describing the first failure
     */
    protected ServiceResponse reconfigureResizedInterfaces(ComputeServer computeServer, Map scvmmOpts, vmId, ResizeRequest resizeRequest) {
        ServiceResponse rtn = removeResizedInterfaces(computeServer, scvmmOpts, vmId, resizeRequest)
        if (!rtn.success) {
            return rtn
        }
        computeServer = getMorpheusServer(computeServer.id)
        rtn = updateResizedInterfaces(computeServer, scvmmOpts, vmId, resizeRequest)
        if (!rtn.success) {
            return rtn
        }
        computeServer = getMorpheusServer(computeServer.id)
        return addResizedInterfaces(computeServer, scvmmOpts, vmId, resizeRequest)
    }

    /**
     * Resolves the target Network / NetworkSubnet / VLAN for a NIC from the UI row's network props
     * (network.id and/or network.subnet). Mirrors provisioning: the subnet VLAN wins over the network VLAN,
     * and 0 means "no VLAN".
     * @return map with network, subnet, vlanId on success; or error on failure; or empty map when nothing was selected
     */
    protected Map resolveResizedInterfaceTarget(Map networkProps, String nicLabel) {
        Map rtn = [:]
        Long targetNetworkId = networkProps?.id ? networkProps.id.toLong() : null
        Long targetSubnetId = networkProps?.subnet ? networkProps.subnet.toLong() : null
        if (!targetNetworkId && !targetSubnetId) {
            return rtn
        }
        NetworkSubnet targetSubnet = targetSubnetId ? context.services.networkSubnet.get(targetSubnetId) : null
        if (targetSubnetId && !targetSubnet) {
            rtn.error = "Unable to find subnet ${targetSubnetId} for ${nicLabel}"
            return rtn
        }
        // a subnet-only selection implies its parent network
        targetNetworkId = targetNetworkId ?: targetSubnet?.networkId
        Network targetNetwork = targetNetworkId ? context.services.cloud.network.get(targetNetworkId) : null
        if (!targetNetwork) {
            rtn.error = "Unable to find network ${targetNetworkId} for ${nicLabel}"
            return rtn
        }
        rtn.network = targetNetwork
        rtn.subnet = targetSubnet
        rtn.vlanId = targetSubnet?.vlanId ?: targetNetwork.vlanId
        return rtn
    }

    /**
     * Reassigns the network (and optional subnet) for existing virtual NICs during a reconfigure/resize operation.
     * For each interface update whose target network/subnet differs from the current one, the change is
     * applied in SCVMM and then persisted on the ComputeServerInterface model. Processing stops at the first failure.
     * <p>
     * SCVMM IP pool handling (the appliance does none of it on this resize path):
     * <ul>
     *   <li>target network backed by an SCVMM pool and row not set to DHCP: an address is granted from the pool
     *       (the user-entered one when the row is static with an IP), bound to the adapter together with the network
     *       change, and recorded as a {@link NetworkPoolIp} on the interface; the grant is revoked if the bind fails</li>
     *   <li>target network without an SCVMM pool: the adapter is switched to Dynamic (SCVMM error 15046 otherwise)</li>
     *   <li>in both cases any pool address the NIC held on its previous network is released afterwards</li>
     * </ul>
     * @param computeServer the server whose NICs are being updated (interfaces must be loaded)
     * @param scvmmOpts SCVMM connection options
     * @param vmId the SCVMM VM external id
     * @param resizeRequest the resize request carrying interfacesUpdate entries; each updateProps map is the desired
     *        interface from the UI and carries the target as network.id and/or network.subnet
     * @return success when every requested NIC change was applied, otherwise an error describing the first failure
     */
    protected ServiceResponse updateResizedInterfaces(ComputeServer computeServer, Map scvmmOpts, vmId, ResizeRequest resizeRequest) {
        ServiceResponse rtn = ServiceResponse.success()
        for (interfaceUpdate in (resizeRequest.interfacesUpdate ?: [])) {
            ComputeServerInterface existing = interfaceUpdate.existingModel
            Map updateProps = interfaceUpdate.updateProps ?: [:]
            if (!existing) {
                continue
            }
            Map networkProps = updateProps.network instanceof Map ? updateProps.network : null
            Long targetNetworkId = networkProps?.id ? networkProps.id.toLong() : null
            Long targetSubnetId = networkProps?.subnet ? networkProps.subnet.toLong() : null
            if (!targetNetworkId && !targetSubnetId) {
                // nothing to reassign (e.g. only a 'connected' toggle) - not supported on SCVMM, skip
                continue
            }
            if (existing.network?.id == targetNetworkId && existing.subnet?.id == targetSubnetId) {
                log.debug("updateResizedInterfaces - NIC ${existing.id} already on network ${targetNetworkId} / subnet ${targetSubnetId}, skipping")
                continue
            }
            Map target = resolveResizedInterfaceTarget(networkProps, "NIC ${existing.id} update")
            if (!target.network) {
                rtn.error = target.error ?: "Unable to resolve target network for NIC ${existing.id} update"
                log.error("updateResizedInterfaces - ${rtn.error}")
                break
            }
            Network targetNetwork = target.network
            NetworkSubnet targetSubnet = target.subnet
            Integer vlanId = target.vlanId
            def iface = computeServer.interfaces?.find { it.id == existing.id } ?: existing
            // captured before leasing so the new grant is never mistaken for an old one when we release below
            List<NetworkPoolIp> previousLeases = getPoolIpHelper().findLeases(computeServer, iface)

            // SCVMM only allows a Static adapter on a network that has an IP pool (error 15046 otherwise), so a
            // move to a pool-less network must switch the adapter to Dynamic. When the target has an SCVMM pool we
            // grant an address from it and bind it to the adapter in the same Set-SCVirtualNetworkAdapter call.
            NetworkPool targetPool = getPoolIpHelper().resolveScvmmPool(targetNetwork)
            String ipMode = resolveResizedInterfaceIpMode(updateProps)
            boolean leaseFromPool = ReconfigurePoolIpHelper.shouldLeaseFromPool(targetPool, ipMode)
            NetworkPoolIp newLease = null
            if (leaseFromPool) {
                String requestedIp = ipMode == 'static' ? resolveResizedInterfaceIpAddress(updateProps) : null
                Map lease = getPoolIpHelper().leasePoolIp(scvmmOpts, targetPool, targetNetwork, computeServer, iface, requestedIp)
                if (!lease.success) {
                    rtn.error = lease.error ?: "Unable to reserve an IP address for NIC ${existing.id} from pool ${targetPool.name}"
                    log.error("updateResizedInterfaces - ${rtn.error}")
                    break
                }
                newLease = lease.poolIp
            }
            def nicProps = [
                    adapterId        : existing.externalId,
                    macAddress       : existing.macAddress,
                    networkExternalId: targetNetwork.externalId,
                    subnetExternalId : targetSubnet?.externalId,
                    vlanEnabled      : vlanId != null && vlanId > 0,
                    vlanId           : vlanId,
                    ipv4AddressType  : leaseFromPool ? 'Static' : 'Dynamic',
                    ipAddress        : newLease?.ipAddress,
                    poolExternalId   : newLease ? targetPool.externalId : null
            ]
            def updateResults = apiService.updateNetworkInterface(scvmmOpts, vmId, nicProps)
            if (updateResults.success != true) {
                rtn.error = updateResults.error ?: "Failed to update network for NIC ${existing.id}"
                log.error("updateResizedInterfaces - ${rtn.error}")
                if (newLease) {
                    Map revoke = getPoolIpHelper().revokeLease(scvmmOpts, targetPool, newLease)
                    if (!revoke.success) {
                        log.warn("updateResizedInterfaces - unable to roll back grant ${newLease.ipAddress}: ${revoke.error}")
                    }
                }
                break
            }
            if (newLease && !getPoolIpHelper().persistLease(newLease)) {
                log.warn("updateResizedInterfaces - bound ${newLease.ipAddress} to NIC ${existing.id} but failed to record the lease in Morpheus")
            }
            // the NIC is on its new network now, so whatever it held on the old one can go back to its pool
            Map release = getPoolIpHelper().releaseLeases(scvmmOpts, previousLeases)
            if (!release.success) {
                log.warn("updateResizedInterfaces - NIC ${existing.id} moved but a previous pool address could not be released: ${release.error}")
            }
            if (computeServer.interfaces?.any { it.id == existing.id }) {
                iface.network = targetNetwork
                iface.subnet = targetSubnet
                applyResizedInterfaceAddressing(iface, targetPool, newLease)
                context.async.computeServer.computeServerInterface.save([iface]).blockingGet()
            } else {
                log.warn("updateResizedInterfaces - NIC ${existing.id} updated in SCVMM but not found on server ${computeServer.id}, skipping persist")
            }
        }
        return rtn
    }

    /** The row's ip mode ('dhcp' / 'static' / 'pool'), looked up on the network sub-map first then the row itself. */
    protected static String resolveResizedInterfaceIpMode(Map rowProps) {
        Map networkProps = rowProps?.network instanceof Map ? rowProps.network : [:]
        return (networkProps.ipMode ?: rowProps?.ipMode)?.toString()?.toLowerCase() ?: null
    }

    /** The user-entered ip address for the row, if any. */
    protected static String resolveResizedInterfaceIpAddress(Map rowProps) {
        Map networkProps = rowProps?.network instanceof Map ? rowProps.network : [:]
        String ip = (networkProps.ipAddress ?: rowProps?.ipAddress)?.toString()?.trim()
        return ip ?: null
    }

    /** Stamps the pool / DHCP state onto the interface model after the adapter was reconfigured in SCVMM. */
    protected static void applyResizedInterfaceAddressing(ComputeServerInterface iface, NetworkPool pool, NetworkPoolIp lease) {
        if (lease) {
            iface.ipAddress = lease.ipAddress
            iface.dhcp = false
            iface.poolAssigned = true
            iface.networkPool = pool
            iface.ipMode = 'pool'
        } else {
            iface.dhcp = true
            iface.poolAssigned = false
            iface.networkPool = null
            iface.ipMode = 'dhcp'
        }
    }

    /**
     * Adds new virtual NICs requested during a reconfigure/resize operation. Each entry in interfacesAdd is the raw
     * UI row map (network.id and/or network.subnet, optional name, ipMode, ipAddress). The adapter is created in SCVMM
     * and a matching ComputeServerInterface is persisted with the returned adapter ID and MAC. When the target network
     * is backed by an SCVMM IP pool (and the row is not DHCP) an address is granted from the pool, bound to the new
     * adapter and recorded as a {@link NetworkPoolIp}; if the bind fails the grant is revoked and the adapter removed
     * again so a failed add leaves nothing behind. Processing stops at the first failure.
     */
    protected ServiceResponse addResizedInterfaces(ComputeServer computeServer, Map scvmmOpts, vmId, ResizeRequest resizeRequest) {
        ServiceResponse rtn = ServiceResponse.success()
        int index = 0
        for (addProps in (resizeRequest.interfacesAdd ?: [])) {
            Map props = (addProps instanceof Map) ? addProps : [:]
            String nicLabel = "new NIC ${props.name ?: (index + 1)}"
            Map target = resolveResizedInterfaceTarget(props.network instanceof Map ? props.network : null, nicLabel)
            if (!target.network) {
                rtn.error = target.error ?: "No network selected for ${nicLabel}"
                log.error("addResizedInterfaces - ${rtn.error}")
                break
            }
            Network targetNetwork = target.network
            NetworkSubnet targetSubnet = target.subnet
            Integer vlanId = target.vlanId
            NetworkPool targetPool = getPoolIpHelper().resolveScvmmPool(targetNetwork)
            String ipMode = resolveResizedInterfaceIpMode(props)
            boolean leaseFromPool = ReconfigurePoolIpHelper.shouldLeaseFromPool(targetPool, ipMode)
            def nicProps = [
                    networkExternalId: targetNetwork.externalId,
                    subnetExternalId : targetSubnet?.externalId,
                    vlanEnabled      : vlanId != null && vlanId > 0,
                    vlanId           : vlanId
            ]
            def addResults = apiService.addNetworkInterface(scvmmOpts, vmId, nicProps)
            if (addResults.success != true) {
                rtn.error = addResults.error ?: "Failed to add ${nicLabel}"
                log.error("addResizedInterfaces - ${rtn.error}")
                break
            }
            int existingCount = computeServer.interfaces?.size() ?: 0
            def iface = new ComputeServerInterface(
                    name: props.name ?: "eth${existingCount}",
                    externalId: addResults.adapterId,
                    macAddress: addResults.macAddress,
                    network: targetNetwork,
                    subnet: targetSubnet,
                    vlanId: (vlanId != null && vlanId > 0) ? vlanId.toString() : null,
                    primaryInterface: false,
                    dhcp: true,
                    ipMode: leaseFromPool ? 'pool' : 'dhcp',
                    displayOrder: existingCount + 1
            )
            context.async.computeServer.computeServerInterface.create([iface], computeServer).blockingGet()
            computeServer = getMorpheusServer(computeServer.id)
            if (leaseFromPool) {
                // the persisted interface is needed first so the lease can be attached to its id
                ComputeServerInterface persisted = computeServer.interfaces?.find { it.externalId == addResults.adapterId } ?: iface
                String requestedIp = ipMode == 'static' ? resolveResizedInterfaceIpAddress(props) : null
                ServiceResponse bind = bindPoolAddressToNewInterface(computeServer, scvmmOpts, vmId, persisted, targetNetwork, targetSubnet, vlanId, targetPool, requestedIp, nicLabel)
                if (!bind.success) {
                    rtn.error = bind.error
                    break
                }
                computeServer = getMorpheusServer(computeServer.id)
            }
            index++
        }
        return rtn
    }

    /**
     * Grants a pool address and binds it to a freshly created adapter. On any failure the grant is revoked and the
     * adapter plus its Morpheus interface are removed so the VM ends up exactly as before the add.
     */
    protected ServiceResponse bindPoolAddressToNewInterface(ComputeServer computeServer, Map scvmmOpts, vmId, ComputeServerInterface iface,
                                                            Network targetNetwork, NetworkSubnet targetSubnet, Integer vlanId,
                                                            NetworkPool targetPool, String requestedIp, String nicLabel) {
        Map lease = getPoolIpHelper().leasePoolIp(scvmmOpts, targetPool, targetNetwork, computeServer, iface, requestedIp)
        if (!lease.success) {
            String error = lease.error ?: "Unable to reserve an IP address for ${nicLabel} from pool ${targetPool.name}"
            log.error("addResizedInterfaces - ${error}")
            rollbackAddedInterface(computeServer, scvmmOpts, vmId, iface, nicLabel)
            return ServiceResponse.error(error)
        }
        NetworkPoolIp newLease = lease.poolIp
        def bindProps = [
                adapterId        : iface.externalId,
                macAddress       : iface.macAddress,
                networkExternalId: targetNetwork.externalId,
                subnetExternalId : targetSubnet?.externalId,
                vlanEnabled      : vlanId != null && vlanId > 0,
                vlanId           : vlanId,
                ipv4AddressType  : 'Static',
                ipAddress        : newLease.ipAddress,
                poolExternalId   : targetPool.externalId
        ]
        def bindResults = apiService.updateNetworkInterface(scvmmOpts, vmId, bindProps)
        if (bindResults.success != true) {
            String error = bindResults.error ?: "Failed to bind pool address ${newLease.ipAddress} to ${nicLabel}"
            log.error("addResizedInterfaces - ${error}")
            Map revoke = getPoolIpHelper().revokeLease(scvmmOpts, targetPool, newLease)
            if (!revoke.success) {
                log.warn("addResizedInterfaces - unable to roll back grant ${newLease.ipAddress}: ${revoke.error}")
            }
            rollbackAddedInterface(computeServer, scvmmOpts, vmId, iface, nicLabel)
            return ServiceResponse.error(error)
        }
        if (!getPoolIpHelper().persistLease(newLease)) {
            log.warn("addResizedInterfaces - bound ${newLease.ipAddress} to ${nicLabel} but failed to record the lease in Morpheus")
        }
        applyResizedInterfaceAddressing(iface, targetPool, newLease)
        context.async.computeServer.computeServerInterface.save([iface]).blockingGet()
        return ServiceResponse.success()
    }

    protected void rollbackAddedInterface(ComputeServer computeServer, Map scvmmOpts, vmId, ComputeServerInterface iface, String nicLabel) {
        try {
            def removeResults = apiService.removeNetworkInterface(scvmmOpts, vmId, [adapterId: iface.externalId, macAddress: iface.macAddress])
            if (removeResults.success != true) {
                log.warn("addResizedInterfaces - unable to roll back adapter for ${nicLabel}: ${removeResults.error}")
                return
            }
            context.async.computeServer.computeServerInterface.remove([iface], computeServer).blockingGet()
        } catch (e) {
            log.warn("addResizedInterfaces - error rolling back ${nicLabel}: ${e.message}")
        }
    }

    /**
     * Removes virtual NICs requested during a reconfigure/resize operation. The adapter is removed from SCVMM
     * (located by adapter ID, falling back to MAC), any SCVMM pool address it held is released, and then the
     * ComputeServerInterface is removed from Morpheus. The primary interface cannot be removed. Processing stops at
     * the first failure.
     */
    protected ServiceResponse removeResizedInterfaces(ComputeServer computeServer, Map scvmmOpts, vmId, ResizeRequest resizeRequest) {
        ServiceResponse rtn = ServiceResponse.success()
        for (ComputeServerInterface toRemove in (resizeRequest.interfacesDelete ?: [])) {
            if (!toRemove) {
                continue
            }
            if (toRemove.primaryInterface) {
                rtn.error = "The primary network interface (${toRemove.name ?: toRemove.id}) cannot be removed"
                log.error("removeResizedInterfaces - ${rtn.error}")
                break
            }
            if (!toRemove.externalId && !toRemove.macAddress) {
                rtn.error = "NIC ${toRemove.name ?: toRemove.id} has no SCVMM adapter ID or MAC address and cannot be removed"
                log.error("removeResizedInterfaces - ${rtn.error}")
                break
            }
            def removeResults = apiService.removeNetworkInterface(scvmmOpts, vmId, [adapterId: toRemove.externalId, macAddress: toRemove.macAddress])
            if (removeResults.success != true) {
                rtn.error = removeResults.error ?: "Failed to remove NIC ${toRemove.name ?: toRemove.id}"
                log.error("removeResizedInterfaces - ${rtn.error}")
                break
            }
            def iface = computeServer.interfaces?.find { it.id == toRemove.id } ?: toRemove
            Map release = getPoolIpHelper().releaseLeases(scvmmOpts, computeServer, iface)
            if (!release.success) {
                log.warn("removeResizedInterfaces - NIC ${toRemove.name ?: toRemove.id} removed but its pool address could not be released: ${release.error}")
            }
            context.async.computeServer.computeServerInterface.remove([iface], computeServer).blockingGet()
            computeServer = getMorpheusServer(computeServer.id)
        }
        return rtn
    }

    private getResizeConfig(Workload workload = null, ComputeServer server = null, ServicePlan plan, Map opts = [:], ResizeRequest resizeRequest) {
        log.debug "getResizeConfig: ${resizeRequest}"
        def rtn = [
                success       : true, allowed: true, hotResize: true, volumeSyncLists: null, requestedMemory: null,
                requestedCores: null, neededMemory: null, neededCores: null, minDynamicMemory: null, maxDynamicMemory: null
        ]
        try {
            // Memory and core changes
            rtn.requestedMemory = resizeRequest.maxMemory
            rtn.requestedCores = resizeRequest?.maxCores
            def currentMemory = server?.maxMemory ?: workload?.server?.maxMemory ?: workload?.maxMemory ?: workload?.getConfigProperty('maxMemory')?.toLong()
            def currentCores = server?.maxCores ?: workload?.maxCores ?: 1
            rtn.neededMemory = rtn.requestedMemory - currentMemory
            rtn.neededCores = (rtn.requestedCores ?: 1) - (currentCores ?: 1)
            setDynamicMemory(rtn, plan)

            // Determine hot-add capability based on VM generation and dynamic memory
            def serverObj = server ?: workload?.server
            if (serverObj?.getConfigProperty('generation') == null) {
                // Legacy server without generation info — safe default to always stop
                rtn.hotResize = false
            } else {
                def hasDynamicMemory = serverObj?.hotResize == true
                // Memory hot-add: allowed if no change or dynamic memory is enabled (both gen 1 and gen 2)
                def memoryHotAdd = (rtn.neededMemory == 0) || (hasDynamicMemory && rtn.neededMemory >= 0)
                // CPU hot-add: only gen 2, only adding (not removing)
                def cpuHotAdd = (rtn.neededCores == 0) || (serverObj?.cpuHotResize == true && rtn.neededCores > 0)
                // Disk operations on SCSI are always hot-addable (both gen 1 and gen 2)
                rtn.hotResize = memoryHotAdd && cpuHotAdd
            }

            // Hyper-V only hot-adds/removes synthetic network adapters on Generation 2 VMs; on Generation 1
            // SCVMM rejects the change with Error 640 unless the VM is powered off. Network reassignment is
            // fine while running on either generation.
            def nicHardwareChange = resizeRequest.interfacesAdd || resizeRequest.interfacesDelete
            if (nicHardwareChange && serverObj?.getConfigProperty('generation') != 'generation2') {
                log.info("getResizeConfig - NIC add/remove on a ${serverObj?.getConfigProperty('generation') ?: 'unknown generation'} VM requires a stop")
                rtn.hotResize = false
            }

            // Disk changes.. see if stop is required
            if (opts.volumes) {
                resizeRequest.volumesUpdate?.each { volumeUpdate ->
                    if (volumeUpdate.existingModel) {
                        //existing disk - resize it
						def volumeCode = volumeUpdate.existingModel.type?.code ?: "standard"
                        if (volumeUpdate.updateProps.maxStorage > volumeUpdate.existingModel.maxStorage) {
							if (volumeCode.contains("differencing")) {
								log.warn("getResizeConfig - Resize is not supported on Differencing Disks  - volume type ${volumeCode}")
								rtn.allowed = false
							} else {
								log.info("getResizeConfig - volumeCode: ${volumeCode}. Volume Resize requested. Current: ${volumeUpdate.existingModel.maxStorage} - requested : ${volumeUpdate.updateProps.maxStorage}")
								rtn.allowed = true
							}
                            if (volumeUpdate.existingModel.rootVolume) {
                                rtn.hotResize = false
                            }
                        }
                    } else {
						// new disk - add it
						log.info("getResizeConfig - Adding new volume ${volumeUpdate.volume}")
						rtn.allowed = true
					}
                }
            }
        } catch (e) {
            log.error("getResizeConfig error - ${e}", e)
        }
        return rtn
    }

    def buildStorageVolume(computeServer, volumeAdd, newCounter) {
        def newVolume = new StorageVolume(
                refType: 'ComputeZone',
                refId: computeServer.cloud.id,
                regionCode: computeServer.region?.regionCode,
                account: computeServer.account,
                // The server Reconfigure form posts unset numeric fields as "" rather than null
                maxStorage: volumeAdd.maxStorage ? volumeAdd.maxStorage.toLong() : null,
                maxIOPS: volumeAdd.maxIOPS ? volumeAdd.maxIOPS.toInteger() : null,
                name: volumeAdd.name,
                displayOrder: newCounter,
                status: 'provisioned',
                deviceDisplayName: getDiskDisplayName(newCounter)
        )
        return newVolume
    }

    /**
     * Returns a String array of block device names i.e. (['vda','vdb','vdc']) in the order
     * of the disk index.
     * @return the String array
     */
    @Override
    String[] getDiskNameList() {
        return diskNames
    }
}
