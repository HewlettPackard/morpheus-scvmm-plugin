// Copyright 2026 Hewlett Packard Enterprise Development LP

package com.morpheusdata.scvmm

import com.bertramlabs.plugins.karman.CloudFile
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.core.util.ComputeUtility
import com.morpheusdata.scvmm.clone.CloneNicPlanner
import com.morpheusdata.scvmm.clone.CloneWizardReconciler
import com.morpheusdata.model.Cloud
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.scvmm.logging.LogInterface
import com.morpheusdata.scvmm.logging.PrefixedLoggerFactory
import groovy.json.JsonOutput

class ScvmmApiService {
    MorpheusContext morpheusContext
    private LogInterface log = PrefixedLoggerFactory.getLogger(ScvmmApiService)

    ScvmmApiService(MorpheusContext morpheusContext) {
        this.morpheusContext = morpheusContext
    }
    static defaultRoot = 'C:\\morpheus'

    /**
     * Resolves the SCVMM controller {@link ComputeServer} from {@code opts}, lazily loading it by
     * {@code opts.controllerServerId} when {@code opts.controllerServer} is not already populated.
     *
     * @param opts command options map (may contain {@code controllerServer} or {@code controllerServerId})
     * @return the resolved controller {@link ComputeServer}, or {@code null} if unavailable
     */
    protected ComputeServer resolveControllerServer(opts) {
        if (!(opts instanceof Map)) {
            return null
        }
        if (opts.controllerServer == null && opts.controllerServerId != null) {
            loadControllerServer(opts)
        }
        if (opts.controllerServer instanceof ComputeServer) {
            return (ComputeServer) opts.controllerServer
        }
        return null
    }

    /**
     * Longest command sent to the controller in a single call. Morpheus core switches long commands to its own
     * temp-file path above 2000 (agent) / 2500 (WinRM) characters, and its WinRM fallback to the Ruby client
     * receives a truncated script when that path fails part-way, so longer scripts are staged by the plugin.
     */
    static final int MAX_INLINE_COMMAND_LENGTH = 1900
    /** Base64 characters per staging call; a multiple of 4 so every chunk is independently valid. */
    static final int STAGED_CHUNK_LENGTH = 1700
    static final String STAGING_DIR = 'C:\\Windows\\Temp'
    static final String SOURCE_DISK_MISSING_MESSAGE = 'The source disk for this image is missing from the SCVMM library'

    def executeCommand(command, opts) {
        String commandText = command?.toString()
        if (commandText != null && commandText.length() > MAX_INLINE_COMMAND_LENGTH) {
            return executeStagedCommand(commandText, opts)
        }
        return executeControllerCommand(commandText, opts)
    }

    /**
     * Runs a long script as a sequence of short calls: base64 chunks are appended to a temp file on the
     * controller, then a short command decodes it and dot-sources it, so it runs in the same scope (and with the
     * same exit-code/stdout semantics) as an inline command. No call exceeds {@link #MAX_INLINE_COMMAND_LENGTH}.
     */
    protected executeStagedCommand(String command, opts) {
        String encoded = command.getBytes('UTF-8').encodeBase64().toString()
        String stagingFile = "${STAGING_DIR}\\morpheus-scvmm-${UUID.randomUUID()}.b64"
        for (int offset = 0; offset < encoded.length(); offset += STAGED_CHUNK_LENGTH) {
            String chunk = encoded.substring(offset, Math.min(encoded.length(), offset + STAGED_CHUNK_LENGTH))
            def out = executeControllerCommand("[System.IO.File]::AppendAllText('${stagingFile}','${chunk}')", opts)
            if (!commandSucceeded(out)) {
                log.warn("Staging ${command.length()}-character command on ${opts?.sshHost ?: 'unknown host'} failed: " +
                        "success=${out?.success} exitCode=${out?.exitCode} error=${out?.error?.toString()?.take(2000)}")
                executeControllerCommand("Remove-Item -LiteralPath '${stagingFile}' -Force -ErrorAction SilentlyContinue", opts)
                return out
            }
        }
        String run = "\$morpheusStagedFile='${stagingFile}'; " +
                "try { \$morpheusStagedScript=[System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String(" +
                "[System.IO.File]::ReadAllText(\$morpheusStagedFile))) } " +
                "finally { Remove-Item -LiteralPath \$morpheusStagedFile -Force -ErrorAction SilentlyContinue }; " +
                ". ([ScriptBlock]::Create(\$morpheusStagedScript))"
        return executeControllerCommand(run, opts)
    }

    protected static boolean commandSucceeded(out) {
        out != null && out.success == true && (out.exitCode == null || out.exitCode.toString() == '0')
    }

    protected executeControllerCommand(String command, opts) {
        ComputeServer controllerServer = resolveControllerServer(opts)
        if (controllerServer?.id && controllerServer.agentInstalled == true) {
            return morpheusContext.executeCommandOnServer(
                    controllerServer,
                    command?.toString(),
                    null,
                    opts.sshUsername?.toString(),
                    opts.sshPassword?.toString(),
                    null,
                    null,
                    null,
                    null,
                    false
            ).blockingGet()
        }
        def winrmPort = opts.sshPort && opts.sshPort != 22 ? opts.sshPort : 5985
        def output = morpheusContext.executeWindowsCommand(opts.sshHost, winrmPort?.toInteger(), opts.sshUsername, opts.sshPassword, command, null, false).blockingGet()
        return output
    }

    def prepareNode(opts) {
        def zoneRoot = opts.zoneRoot ?: defaultRoot
        def command = "mkdir \"${zoneRoot}\\images\""
        def out = executeCommand(command, opts)
        command = "mkdir \"${zoneRoot}\\export\""
        out = executeCommand(command, opts)
        command = "mkdir \"${opts.diskRoot}\""
        out = executeCommand(command, opts)
    }

    protected void pause(long ms) { sleep(ms) }

    def generateCommandString(command, Integer depth = 3) {
        // FormatEnumeration causes lists to show ALL items
        // width value prevents wrapping
        //TODO make sure command does NOT end in a newline otherwise this fails
        "\$FormatEnumerationLimit =-1; ${command} | ConvertTo-Json -Depth ${depth}"
    }

    /**
     * Depth required to fully serialize VM reports that nest per-NIC address arrays:
     * [VMs](0) -> VM(1) -> NetworkAdapters(2) -> adapter(3) -> IPv4Addresses/IPv6Addresses(4).
     * Anything shallower makes ConvertTo-Json stringify the address arrays.
     */
    static final int VM_REPORT_JSON_DEPTH = 5

    /**
     * Normalizes an address payload returned from PowerShell into a list of address strings. ConvertTo-Json
     * collapses arrays beyond its depth into a whitespace/comma-delimited string, so accept either shape.
     */
    static List<String> normalizeAddresses(def addresses) {
        if (!addresses) {
            return []
        }
        if (addresses instanceof Collection || addresses instanceof Object[]) {
            return (addresses as Collection).findAll { it }.collect { it.toString().trim() }.findAll { it } as List<String>
        }
        return addresses.toString().split(/\s*[,;\n]\s*|\s+/).collect { it.trim() }.findAll { it } as List<String>
    }

    def insertContainerImage(opts) {
        log.debug "insertContainerImage: ${opts}"
        def rtn = [success: false, imageExists: false]
        def image = opts.image
        def imageName = image.name
        def imageType = image.imageType
        def imageFolderName = formatImageFolder(imageName)
        // First... see if it is already uploaded to the share
        def rootSharePath = opts.rootSharePath ?: getRootSharePath(opts)
        def tgtFolder = "${rootSharePath}\\images\\$imageFolderName"
        def tgtFullPath = "${tgtFolder}\\$imageName.$imageType"
        def out = wrapExecuteCommand(generateCommandString("Get-SCVirtualHardDisk -VMMServer localhost | where {\$_.SharePath -like \"${tgtFolder}\\*\" -and \$_.State -ne 'Missing'} | Select ID"), opts)

        if (!out.success) {
            throw new Exception("Error in getting Get-SCVirtualHardDisk")
        }
        def vhdBlocks = out.data ?: []
        if (vhdBlocks?.size() == 0) {
            // Upload it (if needed)
            def match = findImage(opts, imageName)
            log.info("findImage: ${match}")
            if (match.imageExists == false) {
                //transfer it to host
                def transferResults = transferImage(opts, image.cloudFiles, imageName)
                log.debug "transferImage: ${transferResults}"
                if (transferResults.success == true) {
                    rtn.success = true
                } else {
                    rtn.msg = 'Error transferring image'
                }
            } else {
                rtn.success = true
            }

            // Import it as a physical resource
            if (rtn.success) {
                def sourcePath = findImage(opts, imageName)?.imageName

                def commands = []
                commands << "\$ignore = Import-SCLibraryPhysicalResource -SourcePath \"$sourcePath\" -SharePath \"$tgtFolder\" -OverwriteExistingFiles -VMMServer localhost"
                commands << "Get-SCVirtualHardDisk | where {\$_.SharePath -like \"${tgtFolder}\\*\" -and \$_.State -ne 'Missing'} | Select ID"
                def importRes = wrapExecuteCommand(generateCommandString(commands.join(";")), opts)
                rtn.imageId = libraryImportSucceeded(importRes) ? firstId(importRes) : null
                String importFailure = null

                if (!rtn.imageId) {
                    log.info("Import-SCLibraryPhysicalResource did not produce a library VHD (${describeResult(importRes)}). Trying with Copy-Item")
                    def copyCommands = []
                    copyCommands << "\$ignore = Copy-Item \"$sourcePath\" \"$tgtFolder\""
                    copyCommands << "\$ignore = Get-SCLibraryShare -VMMServer localhost | Read-SCLibraryShare"
                    copyCommands << "Get-SCVirtualHardDisk | where {\$_.SharePath -like \"${tgtFolder}\\*\" -and \$_.State -ne 'Missing'} | Select ID"
                    def copyResult = wrapExecuteCommand(generateCommandString(copyCommands.join(";")), opts)
                    rtn.imageId = libraryImportSucceeded(copyResult) ? firstId(copyResult) : null
                    if (!rtn.imageId) {
                        log.error("Error in Copy-Item: ${describeResult(copyResult)}")
                        importFailure = importFailureReason(copyResult, importRes, tgtFolder)
                        out.success = false
                    }
                }

                if (!out.success) {
                    throw new Exception("Error in importing physical resource: ${importFailure ?: 'unknown error'}")
                } else {
                    // Delete it from the temp directory
                    deleteImage(opts, imageName)
                }
            }
        } else {
            rtn.success = true
            rtn.imageId = vhdBlocks.first().ID
        }

        return rtn
    }

    /**
     * A library import/copy worked when the command reports success. The error text is not used: commands run through
     * the Morpheus agent report an empty (non-null) error on success, and harmless stderr must not fail an import
     * that produced the VHD.
     */
    protected static boolean libraryImportSucceeded(result) {
        commandSucceeded(result)
    }

    protected static firstId(result) {
        def data = result?.data
        data instanceof List && data ? data.first()?.ID : null
    }

    protected static String describeResult(result) {
        "success=${result?.success}, exitCode=${result?.exitCode}, error=${result?.error?.toString()?.trim() ?: 'none'}"
    }

    /**
     * Reason shown to the user when neither the import nor the Copy-Item fallback produced a library VHD: the SCVMM
     * error text of the fallback, else of the import, else what was observed (exit code or no VHD on the share).
     */
    protected static String importFailureReason(copyResult, importResult, String tgtFolder) {
        String reason = cleanPowerShellError(copyResult?.error) ?: cleanPowerShellError(importResult?.error)
        if (!reason) {
            def failed = [copyResult, importResult].find { it != null && !libraryImportSucceeded(it) }
            reason = failed ? "the command exited with code ${failed.exitCode ?: 'unknown'}" :
                    "no VHD appeared in the SCVMM library under ${tgtFolder}"
        }
        reason.length() > 500 ? reason.take(500) + '...' : reason
    }

    def createServer(opts) {
        log.debug("createServer: ${opts}")

        // failedDisks: requested data disks SCVMM could not add; diskWarnings: other non-fatal disk problems for the customer
        def rtn = [success: false, failedDisks: [], diskWarnings: []]
        def removeTemplateCommands = []
        try {
            def createCommands
            def launchCommand
            def createData
            def cloudInitIsoPath

            //these classes are not supposed to know our domain model or touch gorm - this needs to be out in the calling service
            ComputeServer server
            opts.network = morpheusContext.services.network.get(opts.networkId)
            opts.zone = morpheusContext.services.cloud.get(opts.zoneId)
            loadControllerServer(opts)

            def diskRoot = opts.diskRoot
            def imageFolderName = opts.serverFolder
            def diskFolder = "${diskRoot}\\${imageFolderName}"
            if (opts.isSysprep) {
                //loadControllerServer(opts)
                opts.unattendPath = importScript(opts.cloudConfigUser, diskFolder, imageFolderName, [fileName: 'Unattend.xml'] + opts)
            }

            createCommands = buildCreateServerCommands(opts)

            if (createCommands.hardwareProfileName) {
                removeTemplateCommands << "\$HWProfile = Get-SCHardwareProfile -VMMServer localhost | where { \$_.Name -eq \"${createCommands.hardwareProfileName}\"} ; \$ignore = Remove-SCHardwareProfile -HardwareProfile \$HWProfile;"
            }
            if (createCommands.templateName) {
                removeTemplateCommands << "\$template = Get-SCVMTemplate -VMMServer localhost -Name \"${createCommands.templateName}\";  \$ignore = Remove-SCVMTemplate -VMTemplate \$template -RunAsynchronously;"
            }

            launchCommand = createCommands.launchCommand
            log.info("launchCommand: ${launchCommand}")
            // throw new Exception('blah')
            createData = wrapExecuteCommand(generateCommandString(launchCommand), opts)
            log.debug "run server: ${createData}"

            /*if (removeTemplateCommands) {
                def command = removeTemplateCommands.join(';')
                command += "@()"
                wrapExecuteCommand(generateCommandString(command), opts)
            }*/

            if (createData.success != true) {
                if (createData.error?.contains('which includes generation 2')) {
                    rtn.errorMsg = 'The virtual hard disk selected is not compatible with the template which include generation 2 virtual machine functionality.'
                } else if (createData.error?.contains('which includes generation 1')) {
                    rtn.errorMsg = 'The virtual hard disk selected is not compatible with the template which include generation 1 virtual machine functionality.'
                }
                throw new Exception("Error in launching VM: ${rtn.errorMsg ?: cleanPowerShellError(createData.error) ?: "the command exited with code ${createData.exitCode ?: 'unknown'}"}")
            }

            server = morpheusContext.services.computeServer.get(opts.serverId)//ComputeServer.get(opts.serverId)
            log.info "Create results: ${createData}"

            def newServerExternalId = createData.data && createData.data.size() == 1 && createData.data[0].ObjectType?.toString() == '1' ? createData.data[0].ID : null
            if (!newServerExternalId) {
                throw new Exception("Failed to create VM: ${cleanPowerShellError(createData.error) ?: 'SCVMM did not return the new virtual machine'}")
            }
            opts.externalId = newServerExternalId
            // Make sure we save the externalId ASAP
            server.externalId = newServerExternalId
            server = morpheusContext.services.computeServer.save(server)

            // Find the newly assigned VM information
            def serverCreated = checkServerCreated(opts, opts.externalId)
            log.debug "Servercreated: ${serverCreated}"

            // Server Created - Remove Temporary templates and profiles
            if(removeTemplateCommands) {
                log.info("createServer - removing Temporary Templates and Hardware Profiles")
                def command = removeTemplateCommands.join(';')
                command += "@()"
                wrapExecuteCommand(generateCommandString(command), opts)
            }

            if (serverCreated.success == true) {
                // We have an SCVMM VM
                loadControllerServer(opts)
                //Get the created VM Disk configuration for new server with id opts.externalId
                //expect Map [success:true/false, disks: []]
                def vmDisk = listVirtualDiskDrives(opts,opts.externalId)
                // clone with a disk plan: SCVMM drive ID -> Morpheus clone volume id; null means map by position
                Map cloneDriveVolumeIds = null
                if (opts.cloneDiskPlan && vmDisk.success) {
                    def sourceDrives = listVirtualDiskDrives(opts, opts.cloneVMId)
                    if (sourceDrives.success) {
                        def resolved = resolveCloneInheritedDisks(sourceDrives.disks, vmDisk.disks, opts.cloneDiskPlan)
                        cloneDriveVolumeIds = resolved.driveVolumeIds
                        resolved.removeVhdIds.each { vhdId ->
                            def removeResult = removeDisk(opts, vhdId)
                            log.info("createServer - removed clone copy of a source disk dropped in the clone request (VHD ${vhdId}): ${removeResult?.success}")
                            if (removeResult?.success != true) {
                                rtn.diskWarnings << "A disk removed from the clone request (VHD ${vhdId}) is still attached to the VM: ${cleanPowerShellError(removeResult?.error) ?: 'SCVMM did not confirm the removal'}. Remove it from the VM in SCVMM."
                            }
                        }
                    } else {
                        log.warn("createServer - unable to list source VM ${opts.cloneVMId} disks; mapping clone disks by position")
                    }
                }
                if (vmDisk.success) {
                    log.info("createServer - received current Disk configuration for VM ${opts.externalId}")
                    log.info("createServer - additional volumes - opts.additionalTemplateDisks: ${opts.additionalTemplateDisks}")
                    // TODO We could use diskSpec to provide more meaningful choices for additional disks like the type and format
                    opts.additionalTemplateDisks?.each { diskConfig ->
                        def diskSpec = [
                                //TODO should vhdName come from the UI?
                                vhdName  : "data-${UUID.randomUUID().toString()}",
                                vhdType  : null,  //Use Default
                                vhdFormat: null, //Use Default
                                vhdPath  : null,
                                sizeMb   : (int) (diskConfig.diskSize.toLong()).div(ComputeUtility.ONE_MEGABYTE)
                        ]
                        // Create the additional disks the user requests on the template
                        // Now the Powershell automatically discovers next available bus/lun
                        def result = createAndAttachDisk(opts, diskSpec)
                        log.debug("createServer - add disk result ${result}")
                        if (result?.success != true) {
                            log.warn("createServer - unable to add ${diskSpec.sizeMb} MB disk: ${result?.errOut}")
                            rtn.failedDisks << [volumeId: diskConfig.volumeId, diskSize: diskConfig.diskSize, error: result?.errOut ?: 'unknown error']
                        } else if (cloneDriveVolumeIds != null && diskConfig.volumeId != null && result.disk?.ID) {
                            cloneDriveVolumeIds[result.disk.ID] = diskConfig.volumeId
                        }
                    }
                    log.debug "createServer - finished with adding additionalDisks: ${opts.additionalTemplateDisks}"
                } else {
                    def reason = "unable to read the new VM's disks from SCVMM${vmDisk.error ? ': ' + cleanPowerShellError(vmDisk.error) : ''}"
                    opts.additionalTemplateDisks?.each { diskConfig ->
                        rtn.failedDisks << [volumeId: diskConfig.volumeId, diskSize: diskConfig.diskSize, error: reason]
                    }
                }

                // Special stuff for cloned VMs
                if (opts.cloneVMId) {
                    // Update the VolumeType for the root disk (SCVMM doesn't preserve the VolumeType :( )
                    changeVolumeTypeForClonedBootDisk(opts, opts.cloneVMId, opts.externalId)
                    // Need to re-create the ISO for the original cloned box and mount the ISO
                    if (opts.cloneBaseOpts && opts.cloneBaseOpts.cloudInitIsoNeeded) {
                        rtn.cloneBaseResults = [cloudInitIsoPath: importAndMountIso(opts.cloneBaseOpts.cloudConfigBytes, opts.cloneBaseOpts.diskFolder, opts.cloneBaseOpts.imageFolderName, opts.cloneBaseOpts.clonedScvmmOpts)]
                    }
                }
                // Fetch the disks to create a mapping; volumes whose disk could not be added have no drive to map
                def failedVolumeIds = rtn.failedDisks*.volumeId.findAll { it != null }*.toString() as Set
                def disks = [osDisk: [externalId: ''], dataDisks: opts.dataDisks?.findAll { !(it.id?.toString() in failedVolumeIds) }?.collect { [id: it.id] }, diskMetaData: [:]]
                def diskDrives = listVirtualDiskDrives(opts, opts.externalId)
                def bookDiskIndex = findBootDiskIndex(diskDrives)
                //add property VhdLocation to diskMetaData property Location - this will set the StorageVolume.internalId
                diskDrives.disks?.eachWithIndex { disk, diskIndex ->
                    if (diskIndex == bookDiskIndex) {
                        disks.osDisk.externalId = disk.ID
                        disks.diskMetaData[disk.ID] = [HostVolumeId: disk.HostVolumeId, FileShareId: disk.FileShareId, VhdID: disk.VhdID, Location: disk.VhdLocation, PartitionUniqueId: disk.PartitionUniqueId]
                    } else {
                        if (cloneDriveVolumeIds != null) {
                            assignDataDiskExternalIdByVolume(disks.dataDisks, cloneDriveVolumeIds[disk.ID], disk.ID)
                        } else {
                            assignDataDiskExternalId(disks.dataDisks, diskIndex - 1, disk.ID)
                        }
                        disks.diskMetaData[disk.ID] = [HostVolumeId: disk.HostVolumeId, FileShareId: disk.FileShareId, dataDisk: true, VhdID: disk.VhdID, Location: disk.VhdLocation, PartitionUniqueId: disk.PartitionUniqueId]
                    }

                    log.debug("createServer - instance volume metadata (disks) : ${disks}")
                    //resize disk
                    log.debug ".. about to resize disk ${opts.osDiskSize}"
                    diskRoot = opts.diskRoot
                    imageFolderName = opts.serverFolder
                    diskFolder = "${diskRoot}\\${imageFolderName}"
                    //resizeResponse [success: true/false, errOut: message]
                    def resizeResponse
                    if (opts.osDiskSize) {
                        def osDiskVhdID = disks.diskMetaData[disks.osDisk?.externalId]?.VhdID
                        resizeResponse = resizeDisk(opts, osDiskVhdID, opts.osDiskSize)
                        log.debug("createServer - resizeDisk Response ${resizeResponse}")
                    }

                    // Resize the data disks if template
                    if (opts.isTemplate && opts.templateId && opts.dataDisks) {
                        disks.diskMetaData?.each { externalId, map ->
                            def storageVolume = opts.dataDisks.find { it.externalId == externalId }
                            if (storageVolume) {
                                def diskVhdID = disks.diskMetaData[externalId]?.VhdID
                                resizeResponse = resizeDisk(opts, diskVhdID, storageVolume.maxStorage)
                                log.debug("createServer - resizeDisk Response ${resizeResponse}")
                            }
                        }
                    }
                }

                //cloud init
                if (opts.cloudConfigBytes && !opts.isSysprep) {
                    createDVD(opts)
                    cloudInitIsoPath = importAndMountIso(opts.cloudConfigBytes, diskFolder, imageFolderName, opts)
                }

                // get server details
                def serverDetail = getServerDetails(opts, opts.externalId)
                if (serverDetail.success == true) {
                    rtn.server = [name: opts.name, id: opts.externalId, VMId: serverDetail.server?.VMId, disks: disks]
                    rtn.success = true
                } else {
                    rtn.server = [name: opts.name, id: opts.externalId, VMId: serverDetail.server?.VMId, disks: disks]
                }
            }

            if (cloudInitIsoPath) {
                // Unset the DVD
                rtn.deleteDvdOnComplete = [removeIsoFromDvd: true, deleteIso: cloudInitIsoPath]
            }
            if (opts.unattendPath) {
                deleteUnattend(opts, opts.unattendPath)
            }

            // Perform the remove again... in case they were locked above
            if (removeTemplateCommands) {
                def command = removeTemplateCommands.join(';')
                command += "@()"
                wrapExecuteCommand(generateCommandString(command), opts)
            }
        } catch (e) {
            log.error("createServer error: ${e}", e)
            if (!rtn.errorMsg) {
                rtn.errorMsg = e.message
            }
            removeTemporaryTemplate(removeTemplateCommands, opts)
        }
        return rtn
    }

    /** Best effort: a failed create must not leave its temporary template and hardware profile in the library. */
    protected void removeTemporaryTemplate(List removeTemplateCommands, opts) {
        if (!removeTemplateCommands) {
            return
        }
        try {
            def out = wrapExecuteCommand(generateCommandString(removeTemplateCommands.join(';') + '@()'), opts)
            if (!commandSucceeded(out)) {
                log.warn("createServer - could not remove the temporary template/hardware profile: ${describeResult(out)}")
            }
        } catch (e) {
            log.warn("createServer - could not remove the temporary template/hardware profile: ${e.message}")
        }
    }

    def getServerDetails(opts, externalId) {
        log.debug "getServerDetails: ${externalId}"
        def rtn = [success: false, server: null, networkAdapters: [], error: null]
        try {
            def out = wrapExecuteCommand(generateCommandString("""\$vm = Get-SCVirtualMachine -VMMServer localhost -ID \"${externalId}\";
\$report = @()
if(\$vm) { 
	\$networkAdapters = Get-SCVirtualNetworkAdapter -VMMServer localhost -VM \$vm | where { \$_.Enabled -eq \$true } | Sort-Object SlotId; 
	
	\$data = New-Object PSObject -property @{
		ID=\$vm.ID
		VMId=\$vm.VMId
		Name=\$vm.Name
		Status=([Microsoft.VirtualManager.Utils.VMComputerSystemState]\$vm.Status).toString()
		VirtualMachineState=([Microsoft.VirtualManager.Utils.VMComputerSystemState]\$vm.VirtualMachineState).toString()
		VirtualHardDiskDrives=@(\$vm.VirtualDiskDrives.VirtualHardDisk.ID)
		VirtualDiskDrives=@(\$vm.VirtualDiskDrives.ID)
		ipAddress=''
		internalIp=''
		HostId=\$vm.HostId
		NetworkAdapters=@()
	}
	foreach (\$na in \$networkAdapters) {
		\$nic = New-Object PSObject -property @{
			ID               = \$na.ID
			Name             = \$na.Name
			IPv4Addresses    = @(\$na.IPv4Addresses)
			IPv4AddressType  = \$na.IPv4AddressType.ToString()
			IPv6Addresses    = @(\$na.IPv6Addresses)
			IPv6AddressType  = \$na.IPv6AddressType.ToString()
			MacAddress       = \$na.MacAddress
			VirtualNetworkId = \$na.VMNetwork.ID
			VMNetwork        = \$na.VMNetwork.Name
			VLanID           = \$na.VLanID
			SlotId           = \$na.SlotId
			Enabled          = \$na.Enabled
		}
		\$data.NetworkAdapters += \$nic
	}
	\$report += \$data
} else {
	\$data = New-Object PSObject -property @{
		Error='VM_NOT_FOUND'
	}
	\$report += \$data
}
\$report """), opts)
            if (out.success) {
                def serverData = out.data?.size() > 0 ? out.data.first() : null
                if (!serverData?.Error) {
                    applyPrimaryAdapterIp(serverData as Map)
                    rtn.server = serverData
                    rtn.success = out.success
                } else {
                    rtn.error = serverData.Error
                }
            }
        } catch (e) {
            log.error("getServerDetails error: ${e}", e)
        }
        return rtn
    }

    def refreshVM(opts, externalId) {
        def rtn = [success: false]
        try {
            def out = wrapExecuteCommand(generateCommandString("""\$vm = Get-SCVirtualMachine -VMMServer localhost -ID \"${externalId}\"; 
\$ignore = Read-SCVirtualMachine -VM \$vm """), opts)
            rtn.success = out.success
        } catch (e) {
            log.error("refreshVM error: ${e}", e)
        }
        return rtn
    }

    def discardSavedState(opts, externalId) {
        log.debug "discardSavedState: ${opts}, ${externalId}"
        def rtn = [success: false, server: null, networkAdapters: []]
        try {
            executeCommand("\$vm = Get-SCVirtualMachine -VMMServer localhost -ID \"${externalId}\"; Use-SCDiscardSavedStateVM -VM \$vm;", opts)
        } catch (e) {
            log.error("discardSavedState error: ${e}", e)
        }
        return rtn
    }

    def extractWindowsServerVersion(String osName) {
        // Static map for Windows Server 2022 variants
        def server2022Map = [
                'standard core'     : '2022.std.core',
                'standard desktop'  : '2022.std.desktop',
                'datacenter core'   : '2022.dc.core',
                'datacenter desktop': '2022.dc.desktop',
                'standard'          : '2022.std.core',
                'datacenter'        : '2022.dc.core',
        ]
        // Normalize input
        def lowerName = osName.toLowerCase()

        // Check for 2022 and match variant
        if (lowerName.contains('2022')) {
            def matched = server2022Map.find { variant, code ->
                lowerName.contains(variant)
            }
            return matched ? "windows.server.${matched.value}" : "windows.server.2022"
        }

        // Fallback: extract year and return as-is
        def versionMatch = osName =~ /\b(20\d{2}|2008|2003)\b/
        def version = versionMatch.find() ? versionMatch.group(1) : '2012'
        return "windows.server.${version}"
    }

    def getScvmmServerInfo(opts) {
        def rtn = [success: false]
        def command = 'hostname'
        def out = executeCommand(command, opts)
        log.debug("out: ${out.data}")
        rtn.hostname = cleanData(out.data)
        command = '(Get-ComputerInfo).OsName'
        out = executeCommand(command, opts)
        log.debug("out: ${out.data}")
        rtn.osName = cleanData(out.data)
        command = '(Get-CimInstance Win32_PhysicalMemory | Measure-Object -Property capacity -Sum).sum'
        out = executeCommand(command, opts)
        log.debug("out: ${out.data}")
        rtn.memory = cleanData(out.data, 'TotalPhysicalMemory')
        command = '(Get-CimInstance Win32_DiskDrive | Measure-Object -Property Size -Sum).sum'
        out = executeCommand(command, opts)
        log.debug("out: ${out.data}")
        rtn.disks = cleanData(out.data, 'Size')
        rtn.success = true
        return rtn
    }

    def getCloud(opts) {
        def rtn = [success: false, cloud: null]
        def command = generateCommandString("""\$cloud = Get-SCCloud -VMMServer localhost | where { \$_.ID -eq \'${opts.zone.regionCode}\' }
\$report = @()
if(\$cloud) {
	\$data = New-Object PSObject -property @{
		ID=\$cloud.ID
		Name=\$cloud.Name
		CapabilityProfiles=@(\$cloud.CapabilityProfiles.Name)
	}
	\$report += \$data
}
\$report """)
        def out = wrapExecuteCommand(command, opts)
        log.debug("out: ${out.data}")
        if (out.success) {
            def cloudBlocks = out.data
            if (cloudBlocks) {
                rtn.cloud = cloudBlocks.first()
            }
            rtn.success = true
        }
        return rtn
    }

    def getCapabilityProfiles(opts) {
        def rtn = [success: false, capabilityProfiles: null]
        def command = generateCommandString("Get-SCCapabilityProfile -VMMServer localhost | Select ID,Name")
        def out = wrapExecuteCommand(command, opts)
        log.debug("out: ${out.data}")
        if (out.success) {
            def cloudBlocks = out.data
            if (cloudBlocks) {
                rtn.capabilityProfiles = cloudBlocks
            }
            rtn.success = true
        }
        return rtn
    }

    def listClouds(opts) {
        def rtn = [success: false, clouds: []]
        def command = generateCommandString('Get-SCCloud -VMMServer localhost | Select ID, Name')
        def out = wrapExecuteCommand(command, opts)
        if (out.success) {
            rtn.clouds = out.data
            rtn.success = true
        }
        return rtn
    }

    def listVirtualMachines(opts) {
        def rtn = [success: false, virtualMachines: []]

        def hostGroup = opts.zoneConfig?.hostGroup

        def hasMore = true
        def pageSize = 50
        def fetch = { offset ->

            def commandStr = """\$report = @()"""
            if (!hostGroup) {
                if (opts.zone.regionCode) {
                    commandStr += """
\$cloud = Get-SCCloud -VMMServer localhost | where { \$_.ID -eq \'${opts.zone.regionCode}\' } 
"""
                    commandStr += """
	\$VMs = Get-SCVirtualMachine -VMMServer localhost -Cloud \$cloud | where { \$_.Status -ne 'Missing' } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
	"""
                } else {
                    commandStr += """
	\$VMs = Get-SCVirtualMachine -VMMServer localhost -All | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
	"""
                }
            } else {
                if (opts.zone.regionCode) {
                    commandStr += """
\$cloud = Get-SCCloud -VMMServer localhost | where { \$_.ID -eq \'${opts.zone.regionCode}\' } 
"""
                    commandStr += """
	\$VMs = Get-SCVirtualMachine -VMMServer localhost -Cloud \$cloud | where { \$_.Status -ne 'Missing' -and \$_.HostGroupPath -like '${
                        hostGroup
                    }*' } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
	"""
                } else {
                    commandStr += """
	\$VMs = Get-SCVirtualMachine -VMMServer localhost | where { \$_.Status -ne 'Missing' -and \$_.HostGroupPath -like '${
                        hostGroup
                    }*' } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
	"""
                }
            }
            commandStr += """
				foreach (\$VM in \$VMs) {
					\$data = New-Object PSObject -property @{
						ID=\$VM.ID
						ObjectType=\$VM.ObjectType.ToString()
						VMId=\$VM.VMId
						Name=\$VM.Name
						CPUCount=\$VM.CPUCount
						Memory=\$VM.Memory
						VirtualMachineState=([Microsoft.VirtualManager.Utils.VMComputerSystemState]\$VM.VirtualMachineState).toString()
						MemoryAvailablePercentage=\$VM.MemoryAvailablePercentage
						CPUUtilization=\$VM.CPUUtilization
						TotalSize=0
						UsedSize=0
						HostId=\$VM.HostId
						Disks=@()
                        NetworkAdapters=@()
						IpAddress=''
						InternalIp=''
						OperatingSystem=\$VM.OperatingSystem.Name
						OperatingSystemWindows=\$VM.OperatingSystem.IsWindows
						DynamicMemoryEnabled=\$VM.DynamicMemoryEnabled
						MemoryAssignedMB=\$VM.MemoryAssignedMB
						DynamicMemoryMinimumMB=\$VM.DynamicMemoryMinimumMB
						DynamicMemoryMaximumMB=\$VM.DynamicMemoryMaximumMB
						Generation=\$VM.Generation

					}
		
					\$VHDs = \$VM | Get-SCVirtualDiskDrive
					foreach (\$VHDconf in \$VHDs){
						\$VHD = \$VHDconf.VirtualHardDisk
						\$disk = New-Object PSObject -property @{
							ID=\$VHD.ID
							ObjectType=\$VHDConf.ObjectType.ToString()
							Name=\$VHD.Name
							VHDType=\$VHD.VHDType.ToString()
                            VHDFormat=\$VHD.VHDFormatType.ToString()
							Location=\$VHD.Location
							TotalSize=\$VHD.MaximumSize
							UsedSize=\$VHD.Size
							HostId=\$VHD.HostId
							HostVolumeId=\$VHD.HostVolumeId
							PartitionUniqueId=\$VHD.HostVolume.PartitionUniqueId
							VolumeType=([Microsoft.VirtualManager.Remoting.VolumeType]\$VHDconf.VolumeType).toString()
						}
						\$data.Disks += \$disk
						\$data.TotalSize += \$VHD.MaximumSize
						\$data.UsedSize += \$VHD.Size
					}

					\$VNAs = \$VM | Get-SCVirtualNetworkAdapter
                    foreach (\$VNA in \$VNAs) {
                        # If slotId = 0 set data.ipAddress and data.internalIp from IPv4 or IPv6
                        if (\$VNA.SlotId -eq 0) {
                            if (\$VNA.IPv4Addresses.Count -gt 0) {
                                \$data.IpAddress = \$VNA.IPv4Addresses[0]
                                \$data.InternalIp = \$VNA.IPv4Addresses[0]
                            } elseif (\$VNA.IPv6Addresses.Count -gt 0) {
                                \$data.IpAddress = \$VNA.IPv6Addresses[0]
                                \$data.InternalIp = \$VNA.IPv6Addresses[0]
                            }
                        }
                        \$nic = New-Object PSObject -property @{
                            ID               = \$VNA.ID
                            Name             = \$VNA.Name
                            IPv4Addresses    = @(\$VNA.IPv4Addresses)
                            IPv4AddressType  = \$VNA.IPv4AddressType.ToString()
                            IPv6Addresses    = @(\$VNA.IPv6Addresses)
                            IPv6AddressType  = \$VNA.IPv6AddressType.ToString()
                            MacAddress       = \$VNA.MacAddress
                            VirtualNetworkId = \$VNA.VMNetwork.ID
                            VLanID           = \$VNA.VLanID
                            SlotId           = \$VNA.SlotId
                            Enabled          = \$VNA.Enabled
                        }
                        \$data.NetworkAdapters += \$nic
                    }

					\$report +=\$data
				}
				\$report """


            def command = generateCommandString(commandStr, VM_REPORT_JSON_DEPTH)
            def out = wrapExecuteCommand(command, opts)
            log.debug("out: ${out.data}")
            if (out.success) {
                hasMore = (out.data != '' && out.data != null)
                if (out.data) {
                    rtn.virtualMachines += out.data
                }
                rtn.success = true
            } else {
                hasMore = false
            }
        }

        def currentOffset = 0
        while (hasMore) {
            fetch(currentOffset)
            currentOffset += pageSize
        }

        return rtn
    }

    def listTemplates(Map opts) {
        def rtn = [success: false, templates: []]
        def commandStr = """\$report = @()
\$VMTemplates = Get-SCVMTemplate -VMMServer localhost -All | where { \$_.ID -ne \$_.Name -and \$_.Status -eq 'Normal'}
foreach (\$Template in \$VMTemplates) {
	\$data = New-Object PSObject -property @{
		ID=\$Template.ID
		ObjectType=\$Template.ObjectType.ToString()
		Name=\$Template.Name
		CPUCount=\$Template.CPUCount
		Memory=\$Template.Memory
		OperatingSystem=\$Template.OperatingSystem.Name
		TotalSize=0
		UsedSize=0
		Generation=\$Template.Generation
		Disks=@()
	}

	foreach (\$VHDconf in \$Template.VirtualDiskDrives){
		\$VHD = \$VHDconf.VirtualHardDisk
		\$disk = New-Object PSObject -property @{
			ID=\$VHD.ID
			Name=\$VHD.Name
			VHDType=\$VHD.VHDType.ToString()
            VHDFormat=\$VHD.VHDFormatType.ToString()
			Location=\$VHD.Location
			TotalSize=\$VHD.MaximumSize
			UsedSize=\$VHD.Size
			HostId=\$VHD.HostId
			HostVolumeId=\$VHD.HostVolumeId
			VolumeType=([Microsoft.VirtualManager.Remoting.VolumeType]\$VHDconf.VolumeType).toString()
		}
		\$data.Disks += \$disk
		\$data.TotalSize += \$VHD.MaximumSize
		\$data.UsedSize += \$VHD.Size
	}
	\$report += \$data
}

\$Disks = Get-SCVirtualHardDisk -VMMServer localhost | where { \$_.State -ne 'Missing' }
foreach (\$VHDconf in \$Disks) {
	\$data = New-Object PSObject -property @{
		ID=\$VHDconf.ID
		Name=\$VHDconf.Name
		Location=\$VHDconf.Location
		OperatingSystem=\$VHDconf.OperatingSystem.Name
		TotalSize=\$VHDconf.MaximumSize
		VHDFormatType= ([Microsoft.VirtualManager.Remoting.VHDFormatType]\$VHDconf.VHDFormatType).toString()
		UsedSize=0
		Disks=@()
	}
	\$disk = New-Object PSObject -property @{
		ID=\$VHDconf.ID
		ObjectType=\$VHDConf.ObjectType.ToString()
		Name=\$VHDconf.Name
		VHDType=\$VHDconf.VHDType.ToString()
		VHDFormat=\$VHDconf.VHDFormatType.ToString()
		Location=\$VHDconf.Location
		TotalSize=\$VHDconf.MaximumSize
		UsedSize=\$VHDconf.Size
		HostId=\$VHDconf.HostId
		HostVolumeId=\$VHDconf.HostVolumeId
	}
	\$data.Disks += \$disk
	\$report += \$data
}
\$report """
        def command = generateCommandString(commandStr)
        def out = wrapExecuteCommand(command, opts)
        log.debug("out: ${out.data}")
        if (out.success) {
            // Filter out temporary templates created by SCVMM during provisioning; not intended as user-facing options
            rtn.templates = (out.data ?: []).findAll { template ->
                boolean isTemporaryTemplate = (template?.Name ?: '') ==~ ScvmmConstants.TEMPORARY_TEMPLATE_UUID_PATTERN
                if (isTemporaryTemplate) {
                    log.debug("Filtered temporary template: ${template?.Name}")
                }
                !isTemporaryTemplate
            }
            rtn.success = true
        }
        return rtn
    }

    def listClusters(Map opts) {
        def rtn = [success: false, clusters: []]
        def commandStr = """\$report = @()
		\$Clusters = Get-SCVMHostCluster -VMMServer localhost
		foreach (\$Cluster in \$Clusters) {
			\$data = New-Object PSObject -property @{
				id=\$Cluster.ID
				name=\$Cluster.Name
				hostGroup=\$Cluster.HostGroup.Path
				sharedVolumes=@(\$Cluster.SharedVolumes.Name)
				description=\$Cluster.Description
			}
			\$report +=\$data
		}
		\$report """
        def command = generateCommandString(commandStr)
        def out = wrapExecuteCommand(command, opts)
        if (out.success) {
            rtn.clusters = out.data

            // Scope it down to the HostGroup for the zone (or ALL)
            def clusterScope = opts.zone.getConfigProperty('hostGroup')
            if (clusterScope) {
                rtn.clusters = rtn.clusters?.findAll { it.hostGroup?.startsWith(clusterScope) }
            } else {
                rtn.clusters = rtn.clusters
            }

            rtn.success = true
        }

        return rtn
    }

    def internalListHostGroups(Map opts) {
        def rtn = [success: false, hostGroups: []]
        def commandStr = """Get-SCVMHostGroup -VMMServer localhost | Select-Object @{Name="id";Expression={\$_.ID.Guid}}, @{Name="name";Expression={\$_.Name}}, @{Name="path";Expression={\$_.Path}}, @{Name="parent";Expression={\$_.ParentHostGroup.Name}}, @{Name="root";Expression={\$_.IsRoot}}"""

        def command = generateCommandString(commandStr)
        def out = wrapExecuteCommand(command, opts)
        if (out.success) {
            rtn.hostGroups = out.data
            rtn.success = true
        }
        return rtn
    }

    def listLibraryShares(Map opts) {
        def rtn = [success: false, libraryShares: []]
        def command = """\$report = @()
\$shares = Get-SCLibraryShare -VMMServer localhost 
foreach(\$share in \$shares) {
  \$data = New-Object PSObject -property @{
    ID=\$share.ID
    Name=\$share.Name
    Path=\$share.Path
}
\$report += \$data
}
\$report"""

        def out = wrapExecuteCommand(generateCommandString(command), opts)
        if (out.success) {
            rtn.libraryShares = out.data
            rtn.success = true
        }
        return rtn
    }

    def listHostGroups(opts) {
        def rtn = [success: false, hostGroups: []]
        if (opts.zone.regionCode) {
            def commandStr = """\$report = @()
\$clouds = Get-SCCloud -VMMServer localhost
foreach (\$cloud in \$clouds) {
  \$data = New-Object PSObject -property @{
    ID=\$cloud.ID
    HostGroup=@(\$cloud.HostGroup.Path)
  }
  \$report += \$data
}
\$report"""
            def command = generateCommandString(commandStr)
            def out = wrapExecuteCommand(command, opts)
            log.debug("out: ${out.data}")
            if (out.success) {
                def clouds = out.data
                def cloud = clouds?.find { it.ID == opts.zone?.regionCode }
                def cloudHostGroupPaths = cloud?.HostGroup
                def hostGroups = internalListHostGroups(opts)?.hostGroups
                rtn.hostGroups = hostGroups?.findAll { hg ->
                    def foundMatch = false
                    def currentPath = hg.path
                    cloudHostGroupPaths?.each { cloudHostGroupPath ->
                        if (!foundMatch) {
                            foundMatch = isHostInHostGroup(currentPath, cloudHostGroupPath)
                        }
                    }
                    return foundMatch
                }
                rtn.success = true
            }
        } else {
            def hostGroupsResult = internalListHostGroups(opts)
            rtn.hostGroups = hostGroupsResult?.hostGroups
            rtn.success = hostGroupsResult.success
        }

        return rtn
    }

    def listHosts(Map opts) {
        def rtn = [success: false, hosts: []]

        def hasMore = true
        def pageSize = 10
        def fetch = { offset ->
            def commandStr = """\$report = @()
			\$HostNodes = Get-SCVMHost -VMMServer localhost | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
			foreach (\$HostNode in \$HostNodes) {
				\$data = New-Object PSObject -property @{
					id=\$HostNode.ID
					name=\$HostNode.Name
					status=\$HostNode.OverallStateString
					computerName=\$HostNode.ComputerName
					description=\$HostNode.Description
					cpuReserve=\$HostNode.CPUPercentReserve
					cpuUtilization=\$HostNode.CpuUtilization
					hostGroup=\$HostNode.VMHostGroup.Path
					cluster=\$HostNode.HostCluster.Name
					vmPaths=\$HostNode.VMPaths
					enabled=\$HostNode.AvailableForPlacement
					cpuCount=\$HostNode.PhysicalCPUCount
					coresPerCpu=\$HostNode.CoresPerCPU
					diskReserve=\$HostNode.DiskSpaceReserveMB
					totalStorage=\$HostNode.TotalStorageCapacity
					availableStorage=\$HostNode.AvailableStorageCapacity
					usedStorage=\$HostNode.UsedStorageCapacity
					memoryReserve=\$HostNode.MemoryReserveMB
					diskPaths=\$HostNode.BaseDiskPaths
					totalMemory=\$HostNode.TotalMemory
					availableMemory=\$HostNode.AvailableMemory  
					os=\$HostNode.OperatingSystem.Name
					liveMigration=\$HostNode.SupportsLiveMigration
					remoteEnabled=\$HostNode.RemoteConnectEnabled
					reportPort=\$HostNode.RemoveConnectPort
					migrationSubnets=\$HostNode.MigrationSubne			
					tz=\$HostNode.TimeZone
					hypervVersion=\$HostNode.HyperVVersion
					maxMemoryPerVm=\$HostNode.MaximumMemoryPerVM
					gpus=\$HostNode.GPUs
					hyperVState=([Microsoft.VirtualManager.Remoting.ServiceState]\$HostNode.HyperVState).toString()
				}
				\$report +=\$data
			}
			\$report """

            // availableMemory is in MB
            // totalMemory is in bytes
            // totalStorage in bytes
            // availableStorage in bytes
            // usedStorage in bytes
            // cpuUtilization is percent

            def command = generateCommandString(commandStr)
            def out = wrapExecuteCommand(command, opts)
            if (out.success) {
                hasMore = (out.data != '' && out.data != null)
                if (out.data) {
                    rtn.hosts += out.data
                }
                rtn.success = true
            } else {
                hasMore = false
            }
        }

        def currentOffset = 0
        while (hasMore) {
            fetch(currentOffset)
            currentOffset += pageSize
        }

        return rtn
    }

    def listDatastores(Map opts) {
        def rtn = [success: false, datastores: []]

        def hasMore = true
        def pageSize = 50
		def fetchStorageVolumes = { offset ->
			def commandStr
			if (opts.zone.regionCode) {
				log.debug("Fetching storage volumes for cloud ${opts.zone.regionCode} with offset ${offset} and pageSize ${pageSize}")
				commandStr = """\$report = @()
				\$cloud = Get-SCCloud -VMMServer localhost | Where-Object { \$_.ID -eq  \'${opts.zone.regionCode}\' }
				if (\$cloud) {
					\$cloudHostGroupPath = \$cloud.HostGroup.Path
					\$clusters = Get-SCVMHostCluster -VMMServer localhost | Where-Object { \$_.HostGroup.Path -eq \$cloudHostGroupPath }
					foreach (\$cluster in \$clusters) {
						\$hosts = Get-SCVMHost -VMMServer localhost | Where-Object { \$_.HostCluster.ID -eq \$cluster.ID }
						\$allVolumes = @()
						if (\$hosts.Count -gt 0) {
							\$hostIDs = \$hosts | Select-Object -ExpandProperty ID
							\$allVolumes = Get-SCStorageVolume -VMMServer localhost | Where-Object { \$hostIDs -contains \$_.VMHost.ID } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
						}
						\$allVolumes = \$allVolumes | Sort-Object storageVolumeID -Unique
						foreach (\$StorageVolume in \$allVolumes) {
							\$data = New-Object PSObject -property @{
								id = \$StorageVolume.ID
								name = \$StorageVolume.Name
								storageVolumeID = \$StorageVolume.StorageVolumeID
								partitionUniqueID = \$StorageVolume.PartitionUniqueID
								capacity = \$StorageVolume.Capacity
								freeSpace = \$StorageVolume.FreeSpace
								isClusteredSharedVolume = \$StorageVolume.IsClusterSharedVolume
								vmHost = \$StorageVolume.VMHost.Name
								isAvailableForPlacement = \$StorageVolume.IsAvailableForPlacement
								hostDisk = \$StorageVolume.HostDisk.Name
								size = \$StorageVolume.Size
								mountPoints = \$StorageVolume.MountPoints
							}
							\$report += \$data
						}
					}
				}
				\$report """
			} else {
				// Without a cloud the volumes still have to be limited to the hosts in the cloud's host group,
				// otherwise every volume known to the SCVMM server is imported. Mirrors isHostInHostGroup().
				def hostGroupPath = opts.zone.getConfigProperty('hostGroup')?.toString()?.replace("'", "''")
				log.debug("Fetching storage volumes with no regionCode for host group ${hostGroupPath}")
				commandStr = """\$report = @()
				\$hostGroupPath = '${hostGroupPath ?: ''}'
				\$hosts = Get-SCVMHost -VMMServer localhost
				if (\$hostGroupPath) {
					\$hosts = \$hosts | Where-Object { \$_.VMHostGroup.Path -eq \$hostGroupPath -or \$_.VMHostGroup.Path.StartsWith(\$hostGroupPath + '\\') }
				}
				\$hostIDs = @(\$hosts | Select-Object -ExpandProperty ID)
				\$allVolumes = Get-SCStorageVolume -VMMServer localhost | Where-Object { \$hostIDs -contains \$_.VMHost.ID } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
				foreach (\$StorageVolume in \$allVolumes) {
					\$data = New-Object PSObject -property @{
						id = \$StorageVolume.ID
						name = \$StorageVolume.Name
						storageVolumeID = \$StorageVolume.StorageVolumeID
						partitionUniqueID = \$StorageVolume.PartitionUniqueID
						capacity = \$StorageVolume.Capacity
						freeSpace = \$StorageVolume.FreeSpace
						isClusteredSharedVolume = \$StorageVolume.IsClusterSharedVolume
						vmHost = \$StorageVolume.VMHost.Name
						isAvailableForPlacement = \$StorageVolume.IsAvailableForPlacement
						hostDisk = \$StorageVolume.HostDisk.Name
						size = \$StorageVolume.Size
						mountPoints = \$StorageVolume.MountPoints
					}
					\$report += \$data
				}
				\$report """
			}
			def command = generateCommandString(commandStr)
			def out = wrapExecuteCommand(command, opts)
			log.debug "listDatastores results: ${out.data}"
			if(out.success) {
				hasMore = (out.data != '' && out.data != null)
				if(out.data) {
					rtn.datastores += out.data
				}
				rtn.success = true
			} else {
				log.debug "Return not successful: ${out}"
				hasMore = false
			}
		}

        def currentOffset = 0
        while (hasMore) {
            fetchStorageVolumes(currentOffset)
            currentOffset += pageSize
        }

        return rtn
    }

    def listRegisteredFileShares(Map opts) {
        def rtn = [success: false, datastores: []]

        def hasMore = true
        def pageSize = 50
        def fetchFileShares = { offset ->
            def commandStr = """\$report = @()
\$FileShares = Get-SCStorageFileShare -VMMServer localhost | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
foreach (\$FileShare in \$FileShares){
    \$fileShareDisk = New-Object PSObject -property @{
        ID=\$FileShare.ID
        Name=\$FileShare.Name
        Capacity=\$FileShare.Capacity
        FreeSpace=\$FileShare.FreeSpace
        IsAvailableForPlacement=\$FileShare.IsAvailableForPlacement
        MountPoints=\$FileShare.MountPoints
        ClusterAssociations=@()
        HostAssociations=@()
    }
    
    foreach (\$CA in \$FileShare.ClusterAssociations) {
        \$tmpCluster = New-Object PSObject -property @{
            ClusterID=\$CA.Cluster.ID
            ClusterName=\$CA.Cluster.Name
            HostID=\$CA.Host.ID
            HostName=\$CA.Host.Name
        }
        \$fileShareDisk.ClusterAssociations += \$tmpCluster
    }

    foreach (\$HA in \$FileShare.HostAssociations) {
        \$tmpHost = New-Object PSObject -property @{
            HostID=\$HA.Host.ID
            HostName=\$HA.Host.Name
        }
        \$fileShareDisk.HostAssociations += \$tmpHost
    }

    \$report += \$fileShareDisk
}
\$report """
            def command = generateCommandString(commandStr)
            def out = wrapExecuteCommand(command, opts)
            log.debug "listDatastores results: ${out}"
            if (out.success) {
                hasMore = (out.data != '' && out.data != null)
                if (out.data) {
                    rtn.datastores += out.data
                }
                rtn.success = true
            } else {
                log.debug "Return not successful: ${out}"
                hasMore = false
            }
        }

        def currentOffset = 0
        while (hasMore) {
            fetchFileShares(currentOffset)
            currentOffset += pageSize
        }

        return rtn
    }

    def listAllNetworks(opts) {
        def rtn = [success: true, networks: []]
        try {
            def command = generateCommandString("Get-SCLogicalNetwork -VMMServer localhost | Select ID,Name")
            def out = wrapExecuteCommand(command, opts)
            log.debug("listNetworks: ${out}")
            if (out.success && out.exitCode == '0' && out.data?.size() > 0) {
                def logicalNetworks = out.data
                command = generateCommandString("""\$report = @()
\$networks = Get-SCVMNetwork -VMMServer localhost | Select ID,Name,LogicalNetwork | Sort-Object -Property ID | Select-Object -First 1
foreach (\$network in \$networks) {
	\$data = New-Object PSObject -property @{
		ID=\$network.ID
		Name=\$network.Name
		LogicalNetwork=\$network.LogicalNetwork.Name
	}
	\$report += \$data
}
\$report """)
                out = wrapExecuteCommand(command, opts)
                log.debug("get of networks: ${out}")
                if (out.success && out.exitCode == '0') {
                    if (out.data) {
                        log.debug("list logical networks: ${out}")
                        def networks = out.data
                        logicalNetworks?.each { logicalNetwork ->
                            rtn.networks += networks.findAll { it.LogicalNetwork == logicalNetwork.Name }
                        }
                    }
                } else {
                    if (out.exitCode != '0') {
                        log.info "Fetch of networks resulted in non-zero exit value: ${out}"
                    }
                }
            } else {
                log.info "Error in fetching network info: ${out}"
                rtn.success = false
            }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error fetching all networks list from SCVMM Host"
            log.error("An error occurred attempting to list all networks on SCVMM Host: ${ex.message}", ex)
        }
        return rtn
    }

    def removeOrphanedResourceLibraryItems(opts) {
        log.debug "removeOrphanedResourceLibraryItems: ${opts}"

        def command = """
\$ISOs = Get-SCISO -VMMServer localhost | where { (\$_.State -match "Missing") -and (\$_.Directory.ToString() -like "*morpheus_server_*") }
\$ignore = \$ISOs | Remove-SCISO -RunAsynchronously

\$Scripts = Get-SCScript -VMMServer localhost | where { (\$_.State -match "Missing") -and (\$_.Directory.ToString() -like "*morpheus_server_*") }
\$ignore = \$Scripts | Remove-SCScript -RunAsynchronously"""
        def out = wrapExecuteCommand(generateCommandString(command), opts)
        if (!out.success) {
            log.warn "Error in removeOrphanedResourceLibraryItems: ${out}"
        }
    }

    def listNetworks(opts) {
        def rtn = [success: true, networks: []]
        try {
            def hasMore = true
            def pageSize = 50
            def fetch = { offset ->
                // Must grab the logical networks for the cloud.. then fetch the VMNetworks for each logical network
                def command
                if (opts.zone.regionCode) {
                    def commandStr = """
\$cloud = Get-SCCloud -VMMServer localhost | where { \$_.ID -eq \'${opts.zone.regionCode}\' }
Get-SCLogicalNetwork -VMMServer localhost -Cloud \$cloud | Select ID,Name"""
                    command = generateCommandString(commandStr)
                } else {
                    command = generateCommandString("Get-SCLogicalNetwork -VMMServer localhost | Select ID,Name")
                }

                def out = wrapExecuteCommand(command, opts)
                log.debug("listNetworks: ${out}")
                if (out.success && out.exitCode == '0' && out.data?.size() > 0) {
                    def logicalNetworks = out.data
                    command = generateCommandString("""\$report = @()
\$networks = Get-SCVMNetwork -VMMServer localhost | where {\$_.IsolationType -ne "NoIsolation"} | Select ID,Name,LogicalNetwork,VMSubnet | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize
foreach (\$network in \$networks) {
	\$logicalNetwork = \$network.LogicalNetwork
	\$data = New-Object PSObject -property @{
		ID=\$network.ID
		Name=\$network.Name
		LogicalNetwork=\$logicalNetwork.Name
		Subnets=@()
	}
	\$subnets = \$network.VMSubnet.SubnetVLans | where {\$_.IsVlanEnabled -eq "True" }
	foreach (\$vlan in \$subnets) {	
		\$subnetData = New-Object PSObject -property @{
			ID=\$network.VMSubnet.ID.toString() + "-" + \$vlan.VLanId
			Name=\$network.VMSubnet.Name
			NetworkName=\$logicalNetwork.Name
			LogicalNetworkID=\$logicalNetwork.ID
			Subnet=\$vlan.Subnet
			VLanID=\$vlan.VLanId
		}
		\$data.Subnets += \$subnetData
	}
	\$report += \$data
}
\$report""")
                    out = wrapExecuteCommand(command, opts)
                    log.debug("get of networks: ${out}")
                    if (out.success && out.exitCode == '0') {
                        hasMore = (out.data != '' && out.data != null)
                        if (out.data) {
                            log.debug("list logical networks: ${out}")
                            def networks = out.data

                            logicalNetworks?.each { logicalNetwork ->
                                rtn.networks += networks.findAll { it.LogicalNetwork == logicalNetwork.Name }
                            }
                        }
                    } else {
                        if (out.exitCode != '0') {
                            log.info "Fetch of networks resulted in non-zero exit value: ${out}"
                        }
                        hasMore = false
                    }
                } else {
                    log.info "Error in fetching network info: ${out}"
                    hasMore = false
                    rtn.success = false
                }
            }
            def currentOffset = 0
            while (hasMore) {
                fetch(currentOffset)
                currentOffset += pageSize
            }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error syncing networks list from SCVMM Host"
            log.error("An error occurred attempting to list networks on SCVMM Host: ${ex.message}", ex)
        }
        return rtn
    }

    def listNoIsolationVLans(opts) {
        def rtn = [success: true, networks: []]
        try {
            def hasMore = true
            def pageSize = 50
            def fetch = { offset ->
                def command
                if (opts.zone.regionCode) {
                    def commandStr = """
\$cloud = Get-SCCloud -VMMServer localhost | where { \$_.ID -eq \'${opts.zone.regionCode}\' }
Get-SCLogicalNetwork -VMMServer localhost -Cloud \$cloud | Select ID,Name"""
                    command = generateCommandString(commandStr)
                } else {
                    command = generateCommandString("Get-SCLogicalNetwork -VMMServer localhost | Select ID,Name")
                }
                def out = wrapExecuteCommand(command, opts)
                log.debug("listNetworks: ${out}")
                if (out.success && out.exitCode == '0' && out.data?.size() > 0) {
                    def logicalNetworks = out.data
                    // One entry per VLAN of every "No isolation" VM network, falling back to the VM network itself
                    // (no subnet/VLAN) for untagged (VLAN 0) or site-less networks.
                    command = generateCommandString("""\$report = @()
\$vmnetworks = Get-SCVMNetwork -VMMServer localhost | where { \$_.IsolationType -eq "NoIsolation" } | Sort-Object -Property ID | Select-Object -Skip $offset -First $pageSize

foreach (\$vmnetwork in \$vmnetworks) {
    \$logicalNetwork = \$vmnetwork.LogicalNetwork
    \$added = \$false

    # Case 1: VMSubnet and VLANs exist
    if (\$vmnetwork.VMSubnet -and \$vmnetwork.VMSubnet.SubnetVLans) {
        \$subnets = \$vmnetwork.VMSubnet.SubnetVLans | where { \$_.IsVlanEnabled -eq \$true }
        foreach (\$vlan in \$subnets) {
            \$data = New-Object PSObject -property @{
                ID = \$vmnetwork.ID.ToString() + "-" + \$vlan.VLanId
                Name = \$vlan.VLanId.ToString() + "-" + \$logicalNetwork.Name
                NetworkName = \$logicalNetwork.Name
                LogicalNetworkID = \$logicalNetwork.ID
                Subnet = \$vlan.Subnet
                VLanID = \$vlan.VLanId
            }
            \$report += \$data
            \$added = \$true
        }
    }

    # Case 2: No VMSubnet, but VLAN-enabled logical network definitions exist
    if (-not \$added -and \$logicalNetwork) {
        \$logicalNetworkDefs = Get-SCLogicalNetworkDefinition -VMMServer localhost -LogicalNetwork \$logicalNetwork | where { \$_.IsolationType -eq "None" }
        \$defAdded = \$false
        foreach (\$logicalNetworkDef in \$logicalNetworkDefs) {
            \$subnets = \$logicalNetworkDef.SubnetVLans | where { \$_.IsVlanEnabled -eq \$true }
            foreach (\$vlan in \$subnets) {
                \$data = New-Object PSObject -property @{
                    ID = \$vmnetwork.ID.ToString() + "-" + \$vlan.VLanId
                    Name = \$vlan.VLanId.ToString() + "-" + \$logicalNetwork.Name
                    NetworkName = \$logicalNetworkDef.Name
                    LogicalNetworkID = \$logicalNetwork.ID
                    Subnet = \$vlan.Subnet
                    VLanID = \$vlan.VLanId
                }
                \$report += \$data
                \$defAdded = \$true
            }
        }

        # Case 3: No VLAN-enabled subnets or sites (e.g. untagged VLAN 0): the VM network itself
        if (-not \$defAdded) {
            \$data = New-Object PSObject -property @{
                ID = \$vmnetwork.ID.ToString()
                Name = \$logicalNetwork.Name
                NetworkName = \$logicalNetwork.Name
                LogicalNetworkID = \$logicalNetwork.ID
                Subnet = \$null
                VLanID = \$null
            }
            \$report += \$data
        }
    }
}
\$report""")
                    out = wrapExecuteCommand(command, opts)
                    log.debug("get of networks: ${out}")
                    if (out.success && out.exitCode == '0') {
                        hasMore = (out.data != '' && out.data != null)
                        if (out.data) {
                            log.debug("list logical networks: ${out}")
                            def networks = out.data

                            logicalNetworks?.each { logicalNetwork ->
                                rtn.networks += networks.findAll { it.LogicalNetworkID == logicalNetwork.ID }
                            }
                        }
                    } else {
                        if (out.exitCode != '0') {
                            log.info "Fetch of networks resulted in non-zero exit value: ${out}"
                        }
                        hasMore = false
                    }
                } else {
                    log.info "Error in fetching network info: ${out}"
                    hasMore = false
                    rtn.success = false
                }
            }
            def currentOffset = 0
            while (hasMore) {
                fetch(currentOffset)
                currentOffset += pageSize
            }
            // Several sites of one logical network can carry the same VLAN; keep one network per ID.
            rtn.networks = rtn.networks.unique(false) { it.ID }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error syncing isolation networks list from SCVMM Host"
            log.error("An error occurred attempting to list isolation networks on SCVMM Host: ${ex.message}", ex)
        }
        return rtn
    }

    //
    def listNetworkIPPools(opts) {
        def rtn = [success: true, ipPools: [], networkMapping: []]
        try {
            // Fetch all the Static IP Address pools
            def command = generateCommandString("""\$report = @()   
\$staticPools = Get-SCStaticIPAddressPool -VMMServer localhost
foreach (\$staticPool in \$staticPools) {	
	\$data = New-Object PSObject -property @{
		ID=\$staticPool.ID
		Name=\$staticPool.Name
		NetworkID=\$staticPool.VMSubnet.VMNetwork.ID
		LogicalNetworkID=\$staticPool.LogicalNetworkDefinition.LogicalNetwork.ID
		Subnet=\$staticPool.Subnet
		SubnetID=\$staticPool.VMSubnet.ID
		DefaultGateways=@(\$staticPool.DefaultGateways.IPAddress)
		TotalAddresses=\$staticPool.TotalAddresses
		AvailableAddresses=\$staticPool.AvailableAddresses
		DNSSearchSuffixes=\$staticPool.DNSSearchSuffixes
		DNSServers=\$staticPool.DNSServers
		IPAddressRangeStart=\$staticPool.IPAddressRangeStart
		IPAddressRangeEnd=\$staticPool.IPAddressRangeEnd
	}
	\$report += \$data
}
\$report """)

            def out = wrapExecuteCommand(command, opts)
            log.debug("listNetworkIPPools: ${out}")
            if (out.success && out.exitCode == '0') {
                rtn.ipPools += out.data ?: []
            } else {
                rtn.success = false
            }

            if (rtn.success) {
                // Also fetch the mapping of networks to logical networks which is needed when mapping ip pools to networks
                command = generateCommandString("""\$report = @()   
\$networks = Get-SCVMNetwork -VMMServer localhost | Select ID,Name,LogicalNetwork
foreach (\$network in \$networks) {
	\$data = New-Object PSObject -property @{
		ID=\$network.ID
		Name=\$network.Name
		LogicalNetwork=\$network.LogicalNetwork.Name
		LogicalNetworkId=\$network.LogicalNetwork.ID
	}
	\$report += \$data
}
\$report """)
                out = wrapExecuteCommand(command, opts)
                log.debug("fetch network mapping: ${out}")
                if (out.success && out.exitCode == '0') {
                    rtn.networkMapping += out.data ?: []
                } else {
                    rtn.success = false
                }
            }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error syncing ip pools list from SCVMM Host"
            log.error("An error occurred attempting to list ip pools on SCVMM Host: ${ex.message}", ex)
        }
        return rtn
    }

    static final String GRANT_TO_VIRTUAL_MACHINE = 'VirtualMachine'
    static final String GRANT_TO_VIRTUAL_NETWORK_ADAPTER = 'VirtualNetworkAdapter'

    /**
     * Grants an address from an SCVMM static IP address pool. When {@code ipAddress} is given that specific address is
     * requested, otherwise SCVMM hands out the next available one.
     * <p>
     * {@code grant} optionally scopes the allocation: {@code objectType} ({@code VirtualMachine} by default or
     * {@code VirtualNetworkAdapter}), {@code objectId} (the SCVMM ID of that object) and {@code description}. Grants
     * made for an <em>existing</em> adapter are scoped to it so the allocation is attributable in VMM.
     */
    def reserveIPAddress(opts, poolId, ipAddress = null, Map grant = [:]) {
        def rtn = [success: true, ipAddress: []]
        try {
            def command = generateCommandString(buildReserveIPAddressCommand(poolId, ipAddress, grant))
            def out = wrapExecuteCommand(command, opts)
            log.debug("reserveIPAddress: success=${out.success} exitCode=${out.exitCode} data=${out.data} error=${out.error}")
            if (out.success && out.exitCode == '0') {
                def ipAddressBlock = out.data
                if (ipAddressBlock) {
                    rtn.ipAddress = ipAddressBlock.first()
                }
            } else {
                rtn.success = false
            }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error reserving an IP address from SCVMM"
            log.error("Error reserving an IP address from SCVMM: ${ex.message}", ex)
        }
        return rtn
    }

    /**
     * Builds the Grant-SCIPAddress command for {@link #reserveIPAddress}. The pool is looked up by id; the grant is
     * scoped by {@code grant.objectType} / {@code grant.objectId} when given, requests {@code ipAddress} when given,
     * and carries {@code grant.description} (double quotes escaped for PowerShell). Output is piped through
     * {@code Select-Object ID,Address} so the caller receives the SCVMM grant id and the address.
     */
    static String buildReserveIPAddressCommand(poolId, ipAddress = null, Map grant = [:]) {
        def objectType = grant?.objectType?.toString() ?: GRANT_TO_VIRTUAL_MACHINE
        def args = new StringBuilder("Grant-SCIPAddress -GrantToObjectType \"${objectType}\" -StaticIPAddressPool \$ippool")
        if (grant?.objectId) {
            args << " -GrantToObjectID \"${grant.objectId}\""
        }
        if (ipAddress) {
            args << " -IPAddress \"${ipAddress}\""
        }
        if (grant?.description) {
            args << " -Description \"${grant.description.toString().replace('"', '`"')}\""
        }
        return "\$ippool = Get-SCStaticIPAddressPool -VMMServer localhost -ID \"${poolId}\"; ${args} | Select-Object ID,Address"
    }

    static final String RELEASE_IP_REVOKED = 'revoked'
    static final String RELEASE_IP_ALREADY_RELEASED = 'already-released'

    /**
     * Revokes a granted SCVMM pool address back to its pool. SCVMM returns {@code Assigned} addresses itself when the
     * owning VM is removed, so by the time the appliance asks us to release the grant it is often already gone; a
     * missing grant is therefore treated as success rather than an error.
     */
    def releaseIPAddress(opts, poolId, ipId) {
        def rtn = [success: true]
        try {
            def command = generateCommandString("""\$ipaddress = Get-SCIPAddress -VMMServer localhost -ID \"$ipId\" -ErrorAction SilentlyContinue; \$result = \"${RELEASE_IP_ALREADY_RELEASED}\"; if (\$ipaddress) { \$ignore = Revoke-SCIPAddress \$ipaddress -ReturnToPool \$true; \$result = \"${RELEASE_IP_REVOKED}\" }; \$result""")
            def out = wrapExecuteCommand(command, opts)
            log.info("releaseIPAddress ${ipId} (pool ${poolId}): success=${out.success} exitCode=${out.exitCode} data=${out.data} error=${out.error}")
            if (out.success && out.exitCode == '0') {
                rtn.released = out.data?.first() == RELEASE_IP_REVOKED
                if (!rtn.released) {
                    log.info("releaseIPAddress ${ipId}: grant not present in SCVMM (already released)")
                }
            } else {
                rtn.success = false
                rtn.msg = out.error ?: out.output ?: "Error revoking an IP address from SCVMM"
                log.warn("releaseIPAddress ${ipId} failed: ${rtn.msg}")
            }
        } catch (ex) {
            rtn.success = false
            rtn.msg = "Error revoking an IP address from SCVMM"
            log.error("Error revoking an IP address from SCVMM: ${ex.message}", ex)
        }

        return rtn
    }

    def listVirtualDiskDrives(opts, externalId, name = null) {
        log.info("listVirtualDiskDrives - Getting Virtual Disk info for VMId :${externalId}")
        def rtn = [success: false, disks: []]

        String templateCmd = '''
		#Morpheus will replace items in <%   %>
		$vmId = "<%vmid%>"
		$vhdName = "<%vhdname%>"
		$VM =  Get-SCVirtualMachine -VMMServer localhost -ID $vmId -ErrorAction SilentlyContinue
		if ($VM) {
			if ($vhdName) {
				$disks = Get-SCVirtualDiskDrive -VM $VM | Where-Object {$_.VirtualHardDisk -like $vhdName}
			} else {
				$disks = Get-SCVirtualDiskDrive -VM $VM
			}
		} else {
			$disks = @()
		}
		$report = @()
		foreach ($disk in $disks) {
			$data = [PSCustomObject]@{
				ID=$disk.ID
				Name=$disk.Name
				VolumeType=$disk.VolumeType.ToString()
				BusType=$disk.BusType.ToString()
				Bus=$disk.Bus
				Lun=$disk.Lun
				VhdID=$disk.VirtualHardDisk.ID
				VhdName=$Disk.VirtualHardDisk.Name
				VhdType=$disk.VirtualHardDisk.VHDType.ToString()
				VhdFormat=$disk.VirtualHardDisk.VHDFormatType.ToString()
				VhdLocation=$disk.VirtualHardDisk.Location
				HostVolumeId=$disk.VirtualHardDisk.HostVolumeId
				FileShareId=$disk.VirtualHardDisk.FileShare.ID
				PartitionUniqueId=$disk.VirtualHardDisk.HostVolume.PartitionUniqueId
			}
			$report += $data
		}
		$report 
		'''
        String cmd = templateCmd.stripIndent().trim()
                .replace("<%vmid%>",externalId)
                .replace("<%vhdname%>",name ?: "")
        //Execute
        def out = wrapExecuteCommand(generateCommandString(cmd), opts)
        if (out.success) {
            rtn.disks = out.data
            rtn.success = true
        }
        return rtn
    }

    def resizeDisk(opts, String diskId, Long diskSizeBytes) {
        log.info("resizeDisk - ${diskId} ${diskSizeBytes}")
        String templateCmd = """\$vmId = "<%vmid%>"
		\$diskId = "<%diskid%>"
		\$newSize = <%sizegb%>
		#No replacement code after here
		\$report = [PSCustomObject]@{success=\$true;jobId=\$null;errOut=\$null}
		\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \$vmID
		\$vDisk = Get-SCVirtualDiskDrive -VM \$VM | Where-Object  {\$_.VirtualHardDiskId -eq \$diskId}
		if (\$vDisk) {
			#Check format - can it be expanded
			\$vhd = \$vDisk.VirtualHardDisk
			if (\$vhd.ParentDisk) {
				\$report.success = \$false
				\$report.errOut="Cannot Resize a Differencing Disk or a Disk with Checkpoints"
			} else {
				\$expandParams=@{
					RunAsynchronously=\$true;
					VirtualDiskDrive=\$vDisk;
					VirtualHardDiskSizeGB=\$newSize;
					JobVariable="expandJob"
					ErrorAction="Stop"
				}
				try {
					\$expandedDisk = Expand-SCVirtualDiskDrive @expandParams
					\$report.jobId = \$expandJob.ID
				}
				catch {
					\$report.success = \$false
					\$report.errout = "Expand-SCVirtualDiskDrive raised exception: {0}" -f \$_.Exception.Message
				}
			}
		} else {
			\$report.success = \$false
			\$report.errOut = "Cannot locate VirtualHardDisk ID {0}" -f \$diskId
		}
		\$report 
		"""
        String resizeCmd = templateCmd.stripIndent().trim()
                .replace("<%vmid%>",opts.externalId)
                .replace("<%diskid%>",diskId ?: "")
                .replace("<%sizegb%>","${(int)(diskSizeBytes.toLong()).div(ComputeUtility.ONE_GIGABYTE)}")

        log.debug "resizeDisk: ${resizeCmd}"
        def resizeResults = wrapExecuteCommand(generateCommandString(resizeCmd), opts)
        //resizeResults.data is json payload array - want only the first item
        if (resizeResults.data) {
            def resizeStatus = resizeResults.data.first()
            if (resizeStatus?.success) {
                //Wait on the jobId to complete
                def waitResults = waitForJobToComplete(opts, resizeStatus.jobId)
                return waitResults
            } else {
                log.error("resizeDisk - Error resizing disk. Message : ${resizeStatus.errOut}")
                return resizeStatus
            }
        } else {
            log.warn("resizeDisk - rpc disk not return a usable response - ${resizeResults}")
            return [success:false,errOut: "resizeDisk - did not receive expected response from rpc"]
        }
    }

    def createAndAttachDisk(Map opts, Map diskSpec, Boolean returnDiskDrives=true) {
        log.info("createAndAttachDisk - Adding new Virtual SCSI Disk VHDType:${diskSpec}")
        String templateCmd = '''
        #Morpheus will replace items in <%   %>
        $vmId = "<%vmid%>"
        $vhdName = "<%vhdname%>"
        $sizeMB = <%sizemb%>
        $vhdType = "<%vhdtype%>"
        $vhdFormat = "<%vhdformat%>"
        $vhdPath = "<%vhdpath%>"
        #No replacement code after here
        $report = [PSCustomObject]@{success=$false;BUS=0;LUN=0;vhdId=$null;jobStatus=$null;errOut=$null}
        try {
            $VM = Get-SCVirtualMachine -VMMServer localhost -ID $vmId -ErrorAction Stop
        }
        catch {
            $report.success = $false
            $report.errOut = $_.Exception.Message
            return $report
        }
        
        if ($VM) {
            # Default to FixedSize if not specified
            if ($vhdType -eq "") {$vhdType = "FixedSize"}
            if ($vhdFormat -eq "") {$vhdFormat = if ($VM.Generation -eq 2) {"VHDX"} else {"VHD"}}
            
            # Get both disk drives and DVD drives to check all occupied slots
            $diskDrives = Get-SCVirtualDiskDrive -VM $VM
            $dvdDrives = Get-SCVirtualDVDDrive -VM $VM
            
            # Track occupied slots in a hashtable for efficient lookup
            $occupiedSlots = @{}
            
            # Mark disk drive slots as occupied
            foreach ($drive in $diskDrives) {
                if ($drive.BusType -eq "SCSI") {
                    $slotKey = "$($drive.Bus),$($drive.Lun)"
                    $occupiedSlots[$slotKey] = $true
                }
            }
            
            # Mark DVD drive slots as occupied
            foreach ($drive in $dvdDrives) {
                if ($drive.BusType -eq "SCSI") {
                    $slotKey = "$($drive.Bus),$($drive.Lun)"
                    $occupiedSlots[$slotKey] = $true
                }
            }
    
            # Find first available SCSI slot
            $Bus = 0
            $Lun = 0
            $foundSlot = $false
    
            # Try up to 4 buses with 64 slots each
            for ($b = 0; $b -lt 4 -and -not $foundSlot; $b++) {
                for ($l = 0; $l -lt 64 -and -not $foundSlot; $l++) {
                    $slotKey = "$b,$l"
                    if (-not $occupiedSlots.ContainsKey($slotKey)) {
                        $Bus = $b
                        $Lun = $l
                        $foundSlot = $true
                        break
                    }
                }
            }
    
            # If no slots found, report error
            if (-not $foundSlot) {
                $report.success = $false
                $report.errOut = "No available SCSI slots found on any controller"
                return $report
            }
    
            $addDiskParams = @{
                VMMServer="localhost";
                VM=$VM;
                FileName=$vhdName;
                SCSI=$true;
                Bus=$Bus;
                Lun=$Lun;
                JobVariable="AddDiskJob";
                VirtualHardDiskSizeMB=$sizeMB;
                VirtualHardDiskFormatType=$vhdFormat;
                VolumeType="None";
                ErrorAction="Stop"
            }
            if ($vhdPath -ne "") {$addDiskParams.Add("Path",$vhdPath)}
            if ($vhdType -eq "FixedSize") {$addDiskParams.Add("Fixed",$true)}
            if ($vhdType -eq "DynamicallyExpanding") {$addDiskParams.Add("Dynamic",$true)}
            try {
                $VHD=New-SCVirtualDiskDrive @addDiskParams
                $report.success = $true
                $report.BUS = $Bus
                $report.LUN = $Lun
                $report.jobStatus = $AddDiskJob.Status.ToString()
                $report.vhdId = $VHD.Id
            }
            Catch {
                #Dismiss any failed jobs
                $dismiss = Repair-SCVirtualMachine -VM $VM -Dismiss -Force
                $report.success=$false
                $report.errOut = $_.Exception.Message
                $report.jobStatus = if ($AddDiskJob) { $AddDiskJob.Status.ToString() } else { "Failed" }
            }
        }
        $report
        '''
        def addDiskCmd = templateCmd.stripIndent().trim()
                .replace("<%vmid%>",opts.externalId ?: "")
                .replace("<%vhdname%>",diskSpec.vhdName ?: "data-${UUID.randomUUID().toString()}")
                .replace("<%sizemb%>",diskSpec.sizeMb.toString())
                .replace("<%vhdtype%>",diskSpec.vhdType ?: "")
                .replace("<%vhdformat%>",diskSpec.vhdFormat ?: "")
                .replace("<%vhdpath%>",diskSpec.vhdPath ?: "")
        //Execute
        def out = wrapExecuteCommand(generateCommandString(addDiskCmd), opts)
        if (!out.success) {
            return [success: false, errOut: cleanPowerShellError(out.error) ?: 'Failed to run the add-disk command on SCVMM']
        }
        def report = out.data instanceof List ? out.data[0] : (out.data instanceof Map ? out.data : null)
        if (report?.success != true) {
            return [success: false, errOut: report?.errOut ?: 'SCVMM did not confirm the disk was added']
        }
        if (returnDiskDrives) {
            def listResults = listVirtualDiskDrives(opts, opts.externalId, diskSpec.vhdName)
            if (!listResults.success || !listResults.disks) {
                return [success: false, errOut: "Disk ${diskSpec.vhdName} was added but could not be found on the VM"]
            }
            return [success: true, disk: listResults.disks.first()]
        }
        return [success: true]
    }

    def getDiskName(index, platform = 'linux') {
        if(platform == 'windows')
            return "disk ${index+1}"
        // return windowsDiskNames[index]
        else
            return getDiskNameList()[index]
    }

    def getDiskNameList() {
        return ['sda', 'sdb', 'sdc', 'sdd', 'sde', 'sdf', 'sdg', 'sdh', 'sdi', 'sdj', 'sdk', 'sdl']
    }

    def removeDisk(opts, diskId) {
        def commands = []
        def diskJobGuid = UUID.randomUUID().toString()
        commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${opts.externalId}\""
        commands << "\$VirtualDiskDrive = Get-SCVirtualDiskDrive -VM \$VM | where { \$_.VirtualHardDiskId -eq \"${diskId}\" }"
        commands << "\$ignore = Remove-SCVirtualDiskDrive -VirtualDiskDrive \$VirtualDiskDrive -JobGroup ${diskJobGuid}"
        commands << "\$ignore = Set-SCVirtualMachine -VM \$VM -JobGroup ${diskJobGuid}"
        def cmd = commands.join(';')
        log.debug "removeDisk: ${cmd}"
        return wrapExecuteCommand(generateCommandString(cmd), opts)
    }

    // SCVMM can report more drives than Morpheus has data volumes (e.g. a clone keeps a source disk the user
    // removed in the wizard); the VM already exists here, so skip the extra drive rather than fail.
    protected boolean assignDataDiskExternalId(List dataDisks, int dataIndex, diskId) {
        def size = dataDisks?.size() ?: 0
        // negative indexes keep the existing Groovy list semantics (boot disk not reported first)
        def dataDisk = (dataIndex < size && dataIndex >= -size) ? dataDisks[dataIndex] : null
        if (dataDisk == null) {
            log.warn("createServer - SCVMM disk ${diskId} has no matching Morpheus data volume (index ${dataIndex}, ${size} data volume(s)); leaving it unmapped")
            return false
        }
        dataDisk.externalId = diskId
        return true
    }

    protected boolean assignDataDiskExternalIdByVolume(List dataDisks, volumeId, diskId) {
        def dataDisk = volumeId != null ? dataDisks?.find { it.id?.toString() == volumeId.toString() } : null
        if (dataDisk == null) {
            log.warn("createServer - clone disk ${diskId} has no matching Morpheus data volume; leaving it unmapped")
            return false
        }
        dataDisk.externalId = diskId
        return true
    }

    // SCVMM's clone keeps each source drive in the same BusType/Bus/Lun slot, so a clone drive is identified by
    // the slot of the source drive its Morpheus volume was inherited from. Source volume externalIds may hold
    // either the drive ID or the VHD ID, so both are matched.
    protected Map resolveCloneInheritedDisks(List sourceDrives, List cloneDrives, Map cloneDiskPlan) {
        def slotOf = { drive -> "${drive.BusType}:${drive.Bus}:${drive.Lun}".toString() }
        def cloneDrivesBySlot = (cloneDrives ?: []).collectEntries { [(slotOf(it)): it] }
        def cloneDriveFor = { sourceExternalId ->
            def sourceDrive = sourceExternalId ? sourceDrives?.find { it.ID == sourceExternalId || it.VhdID == sourceExternalId } : null
            sourceDrive ? cloneDrivesBySlot[slotOf(sourceDrive)] : null
        }
        def driveVolumeIds = [:]
        cloneDiskPlan.inherited?.each { Map vol ->
            def cloneDrive = cloneDriveFor(vol.sourceExternalId)
            if (cloneDrive) {
                driveVolumeIds[cloneDrive.ID] = vol.volumeId
            } else {
                log.warn("createServer - no clone drive found for inherited source disk ${vol.sourceExternalId}")
            }
        }
        def removeVhdIds = []
        cloneDiskPlan.removedSourceExternalIds?.each { sourceExternalId ->
            def cloneDrive = cloneDriveFor(sourceExternalId)
            if (cloneDrive?.VhdID) {
                removeVhdIds << cloneDrive.VhdID
            } else {
                log.warn("createServer - no clone drive found for removed source disk ${sourceExternalId}")
            }
        }
        [driveVolumeIds: driveVolumeIds, removeVhdIds: removeVhdIds]
    }

    // A clone always starts with exactly the source's disks, so runWorkload sets expectedCreatedDiskCount for clones.
    protected static int expectedCreatedDiskCount(opts) {
        if (opts.expectedCreatedDiskCount != null) {
            return opts.expectedCreatedDiskCount as int
        }
        return 1 + ((opts.dataDisks?.size() ?: 0) - (opts.additionalTemplateDisks?.size() ?: 0))
    }

    def checkServerCreated(opts, vmId) {
        log.debug "checkServerCreated: ${vmId}"
        def rtn = [success: false]
        try {
            def pending = true
            def attempts = 0
            while (pending) {
                pause(1000l * 5l)
                def serverDetail = getServerDetails(opts, vmId)
                if (serverDetail.success == true) {
                    // There isn't a state on the VM to tell us it is created.. but, if the disk size matches
                    // the expected count.. we are good
                    log.debug "serverStatus: ${serverDetail.server?.Status}, opts.dataDisks: ${opts.dataDisks?.size()}, additionalTemplateDisks: ${opts.additionalTemplateDisks?.size()}"

                     if (serverDetail.server?.Status != 'UnderCreation' &&
                             serverDetail.server?.VirtualDiskDrives?.size() == expectedCreatedDiskCount(opts)) {
                        // additionalTemplateDisks are created after VM creation
                        // data disks are created and attached after vm creation

                    // if(serverDetail.server?.Status != 'UnderCreation' && serverDetail.server?.VirtualDiskDrives?.size() == 1 - (opts.additionalTemplateDisks?.size() ?: 0)) {
                        // additionalTemplateDisks are created after VM creation
                        rtn.success = true
                        rtn.server = serverDetail.server
                        pending = false

                        if (serverDetail.server?.Status == 'Saved') {
                            // Discard saved state... can't modify it if so
                            discardSavedState(opts, vmId)
                        }
                    } else if (serverDetail.server?.Status == 'CreationFailed') {
                        rtn.success = false
                        pending = false
                    }
                }
                attempts++
                if (attempts > 600)
                    pending = false
            }
        } catch (e) {
            log.error("An Exception Has Occurred", e)
        }
        return rtn
    }

    def waitForJobToComplete(opts, jobId) {
        def rtn = [success: false]
        try {
            log.debug "waitForJobToComplete: ${opts} ${jobId}"
            def pending = true
            def attempts = 0
            while (pending) {
                pause(1000l * 5l)
                log.debug "waitForJobToComplete: ${jobId}"
                def getJobResults = getJob(opts, jobId)
                if (getJobResults.success == true && getJobResults.jobDetail) {

                    def status = getJobResults.jobDetail?.Status?.toLowerCase()
                    if (['completed', 'failed', 'succeedwithinfo'].indexOf(status) > -1) {
                        pending = false
                        if (status == 'completed' || status == 'succeedwithinfo') {
                            rtn.success = true
                        }
                    }
                }
                attempts++
                if (attempts > 350)
                    pending = false
            }
        } catch (e) {
            log.error("An Exception Has Occurred", e)
        }
        return rtn
    }

    def getJob(opts, jobId) {
        log.debug "getJob: ${jobId}"
        def rtn = [success: false, jobDetail: null]

        try {
            def command = """\$job = Get-SCJob -VMMServer localhost -ID \"${jobId}\"
\$report = New-Object PSObject -property @{
ID=\$job.ID
Name=\$job.Name
Progress=\$job.Progress
Status=\$job.Status.toString()
}
\$report"""
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            if (!out.success) {
                throw new Exception("Error in getting job")
            }

            rtn.jobDetail = out.data.getAt(0)
            rtn.success = true
        } catch (e) {
            log.error "error in calling job detail: ${e}", e
        }

        return rtn
    }

    /**
     * The server IP must come from the slot 0 adapter: a pool or static address on a secondary NIC is reported
     * by SCVMM straight away, long before the DHCP lease on slot 0, and would otherwise be taken as the primary
     * IP. Sets {@code ipAddress}/{@code internalIp} from slot 0 (or the first adapter with an IPv4 when there is
     * no slot 0) and {@code firstIpv4Address} to the first IPv4 on any adapter, in slot order.
     */
    static void applyPrimaryAdapterIp(Map serverData) {
        List<Map> adapters = serverData?.NetworkAdapters ?: []
        if (!adapters) {
            return
        }
        adapters = adapters.sort(false) { it.SlotId != null ? it.SlotId as Integer : Integer.MAX_VALUE }
        String firstIpv4Address = null
        for (Map adapter in adapters) {
            def ips = normalizeAddresses(adapter.IPv4Addresses)
            if (ips) {
                firstIpv4Address = ips.first()
                break
            }
        }
        Map slot0 = adapters.find { it.SlotId == 0 }
        String primaryIp = slot0 ? normalizeAddresses(slot0.IPv4Addresses)?.find { it } : firstIpv4Address
        serverData.ipAddress = primaryIp ?: ''
        serverData.internalIp = primaryIp ?: ''
        serverData.firstIpv4Address = firstIpv4Address ?: ''
    }

    /** Polls to wait for the slot 0 IP before accepting an IP from another adapter. */
    static final int PRIMARY_IP_GRACE_ATTEMPTS = 60

    def checkServerReady(opts, vmId) {
        def rtn = [success: false]
        try {
            log.debug "checkServerReady: ${opts} ${vmId}"
            def pending = true
            def attempts = 0
            def notFoundAttempts = 0
            def serverId = opts.server.id
            def waitForIp = opts.waitForIp
            while (pending) {
                pause(1000l * 5l)
                log.debug "checkServerReady: ${vmId}"
                ComputeServer server = morpheusContext.services.computeServer.get(serverId)
                opts.server = server
                // Refresh the VM in SCVMM (seems to be needed for it to get the IP for windows)
                refreshVM(opts, vmId)
                def serverDetail = getServerDetails(opts, vmId)
                if (serverDetail.success == true && serverDetail.server) {
                    def scvmmIp = serverDetail.server?.internalIp
                    def ipAddress = scvmmIp ?: server?.externalIp
                    def firstIpv4Address = serverDetail.server?.firstIpv4Address
                    if (!ipAddress && firstIpv4Address && (!waitForIp || attempts >= PRIMARY_IP_GRACE_ATTEMPTS)) {
                        log.info("checkServerReady: ${vmId} slot 0 adapter has no IPv4 after ${attempts} attempts; using ${firstIpv4Address} from another adapter")
                        ipAddress = firstIpv4Address
                    }
                    def adapterSummary = describeAdapters(serverDetail.server?.NetworkAdapters)
                    if (ipAddress) {
                        log.debug("checkServerReady: ${vmId} ip ${ipAddress} found via ${scvmmIp ? 'SCVMM slot 0 adapter' : (ipAddress == firstIpv4Address ? 'another SCVMM adapter' : 'Morpheus externalIp')}; adapters=${adapterSummary}")
                        server.internalIp = ipAddress
                    } else {
                        def waitMsg = "checkServerReady: ${vmId} (${server?.name}) attempt ${attempts + 1}/300 - waiting for SCVMM to report a guest IPv4 on the slot 0 adapter " +
                                "(reported via Hyper-V integration services); state=${serverDetail.server?.VirtualMachineState}, " +
                                "status=${serverDetail.server?.Status}, morpheus externalIp=${server?.externalIp ?: 'none'}, adapters=${adapterSummary}"
                        // Surface progress at INFO roughly once a minute without flooding the log
                        if (attempts % 12 == 0) {
                            log.info(waitMsg)
                        } else {
                            log.debug(waitMsg)
                        }
                    }

                    if (waitForIp && !ipAddress) {
                        // Keep waiting
                    } else {
                        // Most likely, server gets its IP from cloud-init calling back to cloudconfigcontroller/ipaddress... wait for that to happen
                        // Or... if the desire is to NOT install the agent, then we are not expecting an IP address
                        if (serverDetail.server?.VirtualMachineState == 'Running') {
                            rtn.success = true
                            rtn.server = serverDetail.server
                            rtn.server.ipAddress = ipAddress ?: server?.internalIp
                            pending = false
                        } else if (serverDetail.server?.Status == 'CreationFailed') {
                            rtn.success = false
                            rtn.server = serverDetail.server
                            rtn.server.ipAddress = ipAddress ?: server?.internalIp
                            pending = false
                        } else {
                            log.debug("check server loading server: ip: ${server.internalIp}")
                            if (server.internalIp) {
                                rtn.success = true
                                rtn.server = serverDetail.server
                                rtn.server.ipAddress = ipAddress ?: server.internalIp
                                pending = false
                            }
                        }
                    }
                } else {
                    if (serverDetail.error == 'VM_NOT_FOUND') {
                        notFoundAttempts++
                    }
                }

                attempts++
                if (attempts > 300 || notFoundAttempts > 10) {
                    log.warn("checkServerReady: ${vmId} giving up after ${attempts} attempts (vm not found ${notFoundAttempts}x); " +
                            "no IPv4 address was reported by SCVMM for the guest")
                    pending = false
                }
            }
        } catch (e) {
            log.error("An Exception Has Occurred", e)
        }
        return rtn
    }

    /**
     * Compact one-line view of the adapters returned by getServerDetails, e.g.
     * {@code [00:15:5D:E9:36:1F type=Dynamic ips=[] net=cxo-1, 00:15:5D:E9:36:20 type=Static ips=[10.157.232.117] net=cxo-1]}.
     */
    protected String describeAdapters(adapters) {
        if (!adapters) {
            return '[none]'
        }
        def parts = adapters.collect { na ->
            "${na?.MacAddress ?: '?'} type=${na?.IPv4AddressType ?: '?'} ips=${na?.IPv4Addresses ?: []} net=${na?.VMNetwork ?: '?'}"
        }
        return "[${parts.join(', ')}]"
    }

    def startServer(opts, vmId) {
        def rtn = [success: false]
        try {
            // Only start if it isn't already running
            def serverDetail = getServerDetails(opts, vmId)
            if (serverDetail.success == true) {
                if (serverDetail.server?.VirtualMachineState != 'Running') {
                    def out = wrapExecuteCommand(generateCommandString("\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\"; \$ignore = Start-SCVirtualMachine -VM \$VM ${opts.async ? '-RunAsynchronously' : ''}"), opts)
                    rtn.success = out.success
                } else {
                    rtn.msg = 'VM is already powered on'
                    rtn.success = true
                }
            }
        } catch (e) {
            log.error("startServer error: ${e}", e)
        }
        return rtn
    }

    def stopServer(opts, vmId) {
        def rtn = [success: false]
        try {
            def command = """\$VM = Get-SCVirtualMachine -VMMServer localhost  -ID \"${vmId}\"
if(\$VM.Status -ne 'PowerOff') { 
	\$ignore = Stop-SCVirtualMachine -VM \$VM; 
} \$true """
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            rtn.success = out.success
        } catch (e) {
            log.error("stopServer error: ${e}", e)
        }
        return rtn
    }

    def deleteServer(opts, vmId) {
        def rtn = [success: false]
        try {
            def sharePath = opts.rootSharePath ?: getRootSharePath(opts)

            if (sharePath) {
                def serverFolder = "${sharePath}\\${opts.serverFolder}"
                def diskFolder = "${opts.diskRoot}\\${opts.serverFolder}"
                if (!opts.serverFolder) {
                    throw new Exception("serverFolder MUST be specified")
                }
                def command = """\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\"
if(\$VM) { 
  \$ignore = Stop-SCVirtualMachine -VM \$VM -Force
  \$ignore = Remove-SCVirtualMachine -VM \$VM 
} 
\$ignore = Remove-Item -Path  \"${serverFolder}\" -Recurse -Force
\$ignore = Remove-Item -LiteralPath \"${diskFolder}\" -Recurse -Force"""
                def out = wrapExecuteCommand(generateCommandString(command), opts)
                rtn.success = true
            }
        } catch (e) {
            log.error("deleteServer error: ${e}", e)
        }
        return rtn
    }

    def importPhysicalResource(opts, sourcePath, imageFolderName, resourceName) {
        log.debug "importPhysicalResource: ${opts}, ${sourcePath}, ${imageFolderName}, ${resourceName}"
        def rtn = [success: false]
        def rootSharePath = opts.rootSharePath ?: getRootSharePath(opts)

        def sharePath = "${rootSharePath}\\$imageFolderName"
        def command = "New-Item -ItemType directory -Path \"${sharePath}\";Copy-Item -Path \"$sourcePath\" -Destination \"${sharePath}\\${resourceName}\""

        def attempts = 0
        def importOpts = [baseBoxProvisionService: opts.scvmmProvisionService, controllerServer: opts.controllerNode] + opts
        while (!rtn.success && attempts < 5) {
            def out = executeCommand(command, importOpts)
            rtn.success = out.success
            if (!rtn.success) {
                attempts++
                pause(5000)
            }
        }

        if (!rtn.success) {
            throw new Exception("Error in importing physical resource: ${rtn}")
        } else {
            executeCommand("\$libraryshare = Get-SCLibraryShare -VMMServer localhost | where { \$_.Path -eq \"${rootSharePath}\" }; Read-SCLibraryShare -Path \"${sharePath}\" -LibraryShare \$libraryshare", importOpts)
        }
        rtn.success = true
        // Plain String: this path is persisted in the workload config, and Jackson serializes a GString as an object
        rtn.sharePath = "${sharePath}\\${resourceName}".toString()

        return rtn
    }

    def getRootSharePath(opts) {
        def command = """\$report = @()
\$shares = Get-SCLibraryShare -VMMServer localhost 
foreach(\$share in \$shares) {
  \$data = New-Object PSObject -property @{
    ID=\$share.ID
    Name=\$share.Name
    Path=\$share.Path
}
\$report += \$data
}
\$report"""
        def out = wrapExecuteCommand(generateCommandString(command), opts)
        if (!out.success) {
            throw new Exception("Error in getting library share")
        }

        def shareBlocks = out.data
        if (shareBlocks.size() == 0) {
            throw new Exception("No library share found")
        }

        return shareBlocks.first().Path
    }

    def deleteIso(opts, sharePath) {
        def commands = []
        commands << "\$iso = Get-SCISO -VMMServer localhost | where {\$_.SharePath -eq \"$sharePath\"}"
        commands << "\$ignore = Remove-SCISO -ISO \$iso -Force"
        return wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
    }

    def deleteUnattend(opts, unattendPath) {
        def commands = []
        commands << "Remove-Item -Path \"${unattendPath}\" -Force"
        return wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
    }

    // Mounts the library ISO at cdPath in the VM's DVD drive; with no cdPath it ejects whatever is mounted.
    def setCdrom(opts, cdPath = null) {
        log.debug("setCdrom: ${cdPath}")
        def commands = []
        commands << "\$vm = Get-SCVirtualMachine -VMMServer localhost -ID \"$opts.externalId\""
        commands << "\$dvd = Get-SCVirtualDVDDrive -VM \$vm"
        if (cdPath) {
            commands << "\$iso = Get-SCISO -VMMServer localhost | where {\$_.SharePath -eq \"$cdPath\"}"
            commands << "\$ignore = Set-SCVirtualDVDDrive -VirtualDVDDrive \$dvd -Bus \$dvd.Bus -LUN \$dvd.Lun -NoMedia"
            commands << "\$ignore = Set-SCVirtualDVDDrive -VirtualDVDDrive \$dvd -Bus \$dvd.Bus -LUN \$dvd.Lun -ISO \$iso"
        } else {
            commands << "\$ignore = Set-SCVirtualDVDDrive -VirtualDVDDrive \$dvd -Bus \$dvd.Bus -LUN \$dvd.Lun -NoMedia"
        }
        return wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
    }

    def importScript(content, diskFolder, imageFolderName, opts) {
        log.debug "importScript: ${diskFolder}, ${imageFolderName}, ${opts}"
        def scriptPath
        InputStream inputStream = new ByteArrayInputStream(content.getBytes())
        def command = "\$ignore = mkdir \"${diskFolder}\""
        def dirResults = wrapExecuteCommand(generateCommandString(command), opts)
        def fileResults = morpheusContext.services.fileCopy.copyToServer(opts.hypervisor, "${opts.fileName}", "${diskFolder}\\${opts.fileName}", inputStream, opts.cloudConfigBytes?.size(), null, true)
        log.debug ("importScript: fileResults.success: ${fileResults.success}")
        if (!fileResults.success) {
            throw new Exception("Script Upload to SCVMM Host Failed. Perhaps an agent communication issue...${opts.hypervisor.name}")
        }
        def importResults = importPhysicalResource(opts, "${diskFolder}\\${opts.fileName}".toString(), imageFolderName, opts.fileName)
        scriptPath = importResults.sharePath
        return scriptPath
    }

    def createDVD(opts) {
        log.debug "createDVD: ${opts.externalId}"

        // If gen2... ALWAYS -Bus 0
        // If gen1... ALWAYS -Bus 1

        def busNumber = 0
        def lunNumber = opts.scvmmGeneration == 'generation1' ? 0 : 1

        def command = """\$busNumber = ${busNumber}
\$lunNumber = ${lunNumber}
\$externalId = "${opts.externalId}"
\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \$externalId
\$success = \$false
For (\$i=0; \$i -le 10; \$i++) {
	If (\$success -eq \$false) {
		\$jobGuid = New-Guid
		\$ignore = New-SCVirtualDVDDrive -VMMServer localhost -JobGroup \$jobGuid -Bus \$busNumber -LUN \$lunNumber
		\$ignore = Set-SCVirtualMachine -VM \$VM -JobGroup \$jobGuid
		if( -not \$? ) {
			\$lunNumber = \$lunNumber + 1
			\$ignore = Repair-SCVirtualMachine -VM \$VM -Dismiss -Force
		} else {
			\$success = \$true
		}
	}
}

\$report = New-Object -Type PSObject -Property @{
	'success'=\$success
	'BUS'=\$busNumber
	'LUN'=\$lunNumber}
\$report"""

        def out = wrapExecuteCommand(generateCommandString(command), opts)
        if (!out.success) {
            log.warn "Error in creating a DVD: ${out}"
        }
    }

    def importAndMountIso(cloudConfigBytes, diskFolder, imageFolderName, opts) {
        log.debug "importAndMountIso: ${diskFolder}, ${imageFolderName}, ${opts}"
        def cloudInitIsoPath
        def isoAction = [inline: true, action: 'rawfile', content: cloudConfigBytes.encodeAsBase64(), targetPath: "${diskFolder}\\config.iso".toString(), opts: [:]]

        InputStream inputStream = new ByteArrayInputStream(cloudConfigBytes)
        def command = "\$ignore = mkdir \"${diskFolder}\""
        def dirResults = wrapExecuteCommand(generateCommandString(command), opts)
        def fileResults = morpheusContext.services.fileCopy.copyToServer(opts.hypervisor, "config.iso", "${diskFolder}\\config.iso", inputStream, cloudConfigBytes?.size())
        log.debug ("importAndMountIso: fileResults?.success: ${fileResults?.success}")
        if (!fileResults.success) {
            throw new Exception("ISO Upload to SCVMM Host Failed. Perhaps an agent communication issue...${opts.hypervisor.name}")
        }
        def importResults = importPhysicalResource(opts, isoAction.targetPath, imageFolderName, 'config.iso')
        cloudInitIsoPath = importResults.sharePath
        setCdrom(opts, cloudInitIsoPath)
        return cloudInitIsoPath
    }

    def toList(value) {
        [value].flatten()
    }

    def validateServerConfig(Map opts = [:]) {
        log.debug("validateServerConfig: ${opts}")
        def rtn = [success: false, errors: []]
        try {
            if (opts.containsKey('scvmmCapabilityProfile') && !opts.scvmmCapabilityProfile) {
                rtn.errors += [field: 'scvmmCapabilityProfile', msg: 'You must select a capability profile']
            }
            if (opts.containsKey('template') && !opts.template) {
                rtn.errors += [field: 'template', msg: 'Virtual image is required']
            }
            // if(!opts.networkId && opts.networkInterfaces?.size() == 0) {
            // 	rtn.errors += [field: 'networkInterface', msg: 'You must choose a network']
            // }
            if (opts.networkId) {
                // great
            } else if (opts?.networkInterfaces) {
                // JSON (or Map from parseNetworks)
                log.debug("validateServerConfig networkInterfaces: ${opts?.networkInterfaces}")
                opts?.networkInterfaces?.eachWithIndex { nic, index ->
                    def networkId = nic.network?.id ?: nic.network.group
                    log.debug("network.id: ${networkId}")
                    if (!networkId) {
                        rtn.errors << [field: 'networkInterface', msg: 'Network is required']
                    }
                    if (nic.ipMode == 'static' && !nic.ipAddress) {
                        rtn.errors = [field: 'networkInterface', msg: 'You must enter an ip address']
                    }
                }
            } else if (opts?.networkInterface) {
                // UI params
                log.debug("validateServerConfig networkInterface: ${opts.networkInterface}")
                toList(opts?.networkInterface?.network?.id)?.eachWithIndex { networkId, index ->
                    log.debug("network.id: ${networkId}")
                    if (networkId?.length() < 1) {
                        rtn.errors << [field: 'networkInterface', msg: 'Network is required']
                    }
                    if (networkInterface[index].ipMode == 'static' && !networkInterface[index].ipAddress) {
                        rtn.errors = [field: 'networkInterface', msg: 'You must enter an ip address']
                    }
                }
            } else {
                rtn.errors << [field: 'networkId', msg: 'Network is required']
            }
            if (opts.containsKey('nodeCount') && opts.nodeCount == '') {
                rtn.errors += [field: 'nodeCount', msg: 'You must indicate number of hosts']
            }
            rtn.success = (rtn.errors.size() == 0)
            log.debug "validateServer results: ${rtn}"
        } catch (e) {
            log.error "error in validateServerConfig: ${e}", e
        }
        return rtn
    }

    def updateServer(opts, vmId, updates = [:]) {
        log.debug("updateServer: vmId: ${vmId}, updates: ${updates}")
        def rtn = [success: false]
        try {
            def minDynamicMemory = updates.minDynamicMemory ? (int) updates.minDynamicMemory.div(ComputeUtility.ONE_MEGABYTE) : null
            def maxDynamicMemory = updates.maxDynamicMemory ? (int) updates.maxDynamicMemory.div(ComputeUtility.ONE_MEGABYTE) : null

            if (updates.maxMemory || updates.maxCores || minDynamicMemory || maxDynamicMemory) {
                def command = "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\";"
                if (updates.maxCores) {
                    command += "\$ignore = Set-SCVirtualMachine -VM \$VM -CPUCount ${updates.maxCores};"
                }

                if (updates.maxMemory) {
                    def maxMemory = (int) updates.maxMemory.div(ComputeUtility.ONE_MEGABYTE)
                    command += "\$maxMemory = ${maxMemory};"
                    command += "\$minDynamicMemory = ${minDynamicMemory ?: '$null'};"
                    command += "\$maxDynamicMemory = ${maxDynamicMemory ?: '$null'};"
                    command += "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\";"
                    command += "if(\$minDynamicMemory -and \$maxDynamicMemory -eq \$null) { \$maxDynamicMemory = [int32]::MaxValue };"
                    command += "if(\$maxDynamicMemory -and \$minDynamicMemory -eq \$null) { \$minDynamicMemory = 32 };"
                    command += "\$dynamicMemoryEnabled = (\$minDynamicMemory -ne \$null);"
                    command += "if(\$dynamicMemoryEnabled -eq \$true -and \$minDynamicMemory -gt \$maxMemory) { \$maxMemory = \$minDynamicMemory };"
                    command += "if(\$dynamicMemoryEnabled) { \$ignore = Set-SCVirtualMachine -VM \$VM -DynamicMemoryEnabled \$true -MemoryMB \$maxMemory -DynamicMemoryMinimumMB \$minDynamicMemory -DynamicMemoryMaximumMB \$maxDynamicMemory } else { \$ignore = Set-SCVirtualMachine -VM \$VM -DynamicMemoryEnabled \$false -MemoryMB \$maxMemory };"
                    command += "\$true"
                    // Add logic to handle dynamic memory... if the startup memory is lower than dynamic max memory, it won't start.  So, set them equal
                }

                log.debug "updateServer: ${command}"
                def out = wrapExecuteCommand(generateCommandString(command), opts)
                log.debug "updateServer results: ${out}"
                rtn.success = out.success && out.exitCode == '0'
            } else {
                log.debug("No updates for server: ${vmId}")
                rtn.success = true
            }
        } catch (e) {
            log.error "updateServer error: ${e}", e
        }
        return rtn
    }

    /**
     * Reassigns an existing virtual network adapter on a VM to a different VM network (and optional subnet/VLAN).
     * Used during instance reconfigure to change the network attached to a NIC.
     * @param opts connection options
     * @param vmId the SCVMM VM external id
     * @param nicProps map with: adapterId (SCVMM adapter ID), macAddress (fallback matcher),
     *        networkExternalId (VMNetwork ID), subnetExternalId (optional VMSubnet ID),
     *        vlanEnabled (Boolean), vlanId (Integer),
     *        ipv4AddressType (optional, 'Dynamic' or 'Static'; when omitted the adapter keeps its current type).
     *        Pass 'Dynamic' when the target network has no SCVMM IP pool: SCVMM refuses to attach a Static adapter
     *        to a network without a pool (error 15046).
     *        ipAddress + poolExternalId (optional, must be given together): binds the adapter to that static IPv4
     *        address (implies ipv4AddressType Static). The address must already have been granted to this adapter
     *        via {@link #reserveIPAddress}; the pool id is only validated. The bind deliberately does <b>not</b>
     *        pass {@code -IPv4AddressPools}: that switch asks VMM to allocate from the pool for the adapter, which
     *        makes VMM hand out a second address next to the one already granted.
     * @return map with success flag
     */
    def updateNetworkInterface(opts, vmId, Map nicProps = [:]) {
        log.debug("updateNetworkInterface: vmId: ${vmId}, nicProps: ${nicProps}")
        def rtn = [success: false]
        try {
            def adapterId = nicProps.adapterId
            def macAddress = nicProps.macAddress
            def networkExternalId = nicProps.networkExternalId?.toString()?.take(36)
            def subnetExternalId = nicProps.subnetExternalId?.toString()?.take(36)
            def vlanEnabled = nicProps.vlanEnabled == true && nicProps.vlanId != null
            def vlanId = nicProps.vlanId
            def ipAddress = nicProps.ipAddress?.toString()?.trim() ?: null
            def poolExternalId = nicProps.poolExternalId?.toString()?.take(36) ?: null
            def ipv4AddressType = nicProps.ipv4AddressType?.toString()
            if (ipAddress || poolExternalId) {
                if (!ipAddress || !poolExternalId) {
                    rtn.error = 'Both ipAddress and poolExternalId are required to bind a static pool address'
                    log.error("updateNetworkInterface: ${rtn.error}")
                    return rtn
                }
                if (!(ipAddress ==~ /^[0-9]{1,3}(\.[0-9]{1,3}){3}$/)) {
                    rtn.error = "Invalid IPv4 address ${ipAddress} for NIC update"
                    log.error("updateNetworkInterface: ${rtn.error}")
                    return rtn
                }
                if (ipv4AddressType == 'Dynamic') {
                    rtn.error = 'A static pool address cannot be bound to a Dynamic adapter'
                    log.error("updateNetworkInterface: ${rtn.error}")
                    return rtn
                }
                ipv4AddressType = 'Static'
            }
            if (ipv4AddressType && !(ipv4AddressType in ['Dynamic', 'Static'])) {
                rtn.error = "Invalid IPv4 address type ${ipv4AddressType} for NIC update"
                log.error("updateNetworkInterface: ${rtn.error}")
                return rtn
            }

            if (!networkExternalId) {
                rtn.error = 'No target network provided for NIC update'
                log.error("updateNetworkInterface: ${rtn.error}")
                return rtn
            }
            if (!adapterId && !macAddress) {
                rtn.error = 'No adapter identifier provided for NIC update'
                log.error("updateNetworkInterface: ${rtn.error}")
                return rtn
            }

            def commands = []
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\""
            def adapterFilter = adapterId ? "\$_.ID -eq \"${adapterId}\"" : "\$_.MACAddress -eq \"${macAddress}\""
            commands << "\$VirtualNetworkAdapter = Get-SCVirtualNetworkAdapter -VMMServer localhost -VM \$VM | where { ${adapterFilter} } | Select-Object -First 1"
            commands << "if (-not \$VirtualNetworkAdapter) { Write-Error \"Network adapter not found\"; Exit 24 }"
            commands << "\$VMNetwork = Get-SCVMNetwork -VMMServer localhost -ID \"${networkExternalId}\""
            commands << "if (-not \$VMNetwork) { Write-Error \"VM network ${networkExternalId} not found\"; Exit 25 }"
            if (subnetExternalId) {
                commands << "\$VMSubnet = Get-SCVMSubnet -VMMServer localhost -ID \"${subnetExternalId}\""
                commands << "if (-not \$VMSubnet) { Write-Error \"VM subnet ${subnetExternalId} not found\"; Exit 26 }"
            }
            if (poolExternalId) {
                commands << "\$IPPool = Get-SCStaticIPAddressPool -VMMServer localhost -ID \"${poolExternalId}\""
                commands << "if (-not \$IPPool) { Write-Error \"Static IP address pool ${poolExternalId} not found\"; Exit 28 }"
            }
            def vlanArgs = vlanEnabled ? "-VLanEnabled \$true -VLanID ${vlanId}" : "-VLanEnabled \$false"
            def subnetArg = subnetExternalId ? "-VMSubnet \$VMSubnet" : ""
            def addressTypeArg = ipv4AddressType ? "-IPv4AddressType ${ipv4AddressType}" : ""
            def poolArgs = poolExternalId ? "-IPv4Addresses \"${ipAddress}\"" : ""
            commands << "\$ignore = Set-SCVirtualNetworkAdapter -VirtualNetworkAdapter \$VirtualNetworkAdapter -VMNetwork \$VMNetwork ${subnetArg} ${vlanArgs} ${addressTypeArg} ${poolArgs}"
            commands << "if (-not \$?) { Exit 27 }"
            commands << "\$true"

            def command = commands.join(';')
            log.debug "updateNetworkInterface: ${command}"
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            log.debug "updateNetworkInterface results: success=${out.success} exitCode=${out.exitCode} data=${out.data} error=${out.error}"
            rtn.success = out.success && out.exitCode == '0'
            if (!rtn.success) {
                rtn.error = cleanPowerShellError(out.error) ?: out.msg ?: 'Failed to update network adapter'
            }
        } catch (e) {
            log.error "updateNetworkInterface error: ${e}", e
            rtn.error = e.message
        }
        return rtn
    }

    /**
     * Converts a PowerShell remoting error stream into a readable message. PowerShell emits errors as CLIXML
     * ({@code #< CLIXML <Objs ...><S S="Error">...</S>}) with CR/LF encoded as {@code _x000D__x000A_}; this
     * extracts the error strings and drops the "To restart the job" / stack-position noise so the UI shows
     * the actual SCVMM message (e.g. "The virtual machine must be in either the Poweroff or Stored state ...").
     * Non-CLIXML input is returned trimmed.
     */
    static String cleanPowerShellError(raw) {
        def text = raw?.toString()?.trim()
        if (!text) return null
        if (!text.contains('<Objs') || !text.contains('<S S=')) return text
        def lines = []
        def matcher = text =~ /(?s)<S S="(?:Error|Warning)">(.*?)<\/S>/
        while (matcher.find()) {
            def line = matcher.group(1)
                .replace('_x000D__x000A_', '\n').replace('_x000D_', '\n').replace('_x000A_', '\n')
                .replace('&gt;', '>').replace('&lt;', '<').replace('&quot;', '"').replace('&apos;', "'").replace('&amp;', '&')
                .trim()
            if (line) lines << line
        }
        def noise = ~/^(To restart the job|PS>|At line:|\+ |\s*\+ CategoryInfo|\s*\+ FullyQualifiedErrorId)/
        def cutoff = lines.findIndexOf { it ==~ /^To restart the job.*/ }
        def kept = (cutoff >= 0 ? lines.take(cutoff) : lines).findAll { !(it =~ noise) }
        def message = kept.join(' ').replaceAll(/\s+/, ' ').trim()
        return message ?: text
    }

    /**
     * Adds a new virtual network adapter to an existing VM.
     * @param opts scvmm connection opts
     * @param vmId the SCVMM VM ID
     * @param nicProps map with keys:
     *        networkExternalId (VMNetwork ID), subnetExternalId (optional VMSubnet ID),
     *        vlanEnabled (Boolean), vlanId (Integer)
     * @return map with success flag and, on success, adapterId / slotId / macAddress of the created adapter.
     *         macAddress is usually null: the adapter is created with a dynamic MAC, which Hyper-V assigns only
     *         when the VM powers on; VirtualMachineSync back-fills it. On failure error carries the SCVMM message.
     */
    def addNetworkInterface(opts, vmId, Map nicProps = [:]) {
        log.debug("addNetworkInterface: vmId: ${vmId}, nicProps: ${nicProps}")
        def rtn = [success: false]
        try {
            def networkExternalId = nicProps.networkExternalId?.toString()?.take(36)
            def subnetExternalId = nicProps.subnetExternalId?.toString()?.take(36)
            def vlanEnabled = nicProps.vlanEnabled == true && nicProps.vlanId != null
            def vlanId = nicProps.vlanId

            if (!networkExternalId) {
                rtn.error = 'No target network provided for NIC add'
                log.error("addNetworkInterface: ${rtn.error}")
                return rtn
            }

            def commands = []
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\""
            commands << "if (-not \$VM) { Write-Error \"Virtual machine ${vmId} not found\"; Exit 23 }"
            commands << "\$VMNetwork = Get-SCVMNetwork -VMMServer localhost -ID \"${networkExternalId}\""
            commands << "if (-not \$VMNetwork) { Write-Error \"VM network ${networkExternalId} not found\"; Exit 25 }"
            if (subnetExternalId) {
                commands << "\$VMSubnet = Get-SCVMSubnet -VMMServer localhost -ID \"${subnetExternalId}\""
                commands << "if (-not \$VMSubnet) { Write-Error \"VM subnet ${subnetExternalId} not found\"; Exit 26 }"
            }
            def vlanArgs = vlanEnabled ? "-VLanEnabled \$true -VLanID ${vlanId}" : "-VLanEnabled \$false"
            def subnetArg = subnetExternalId ? "-VMSubnet \$VMSubnet" : ""
            commands << "\$NIC = New-SCVirtualNetworkAdapter -VM \$VM -VMNetwork \$VMNetwork ${subnetArg} ${vlanArgs} -Synthetic -MACAddressType Dynamic -IPv4AddressType Dynamic -IPv6AddressType Dynamic -EnableVMNetworkOptimization \$false -EnableMACAddressSpoofing \$false -EnableGuestIPNetworkVirtualizationUpdates \$false"
            commands << "if (-not \$? -or -not \$NIC) { Exit 27 }"
            commands << "\$NIC | Select-Object ID, MACAddress, SlotId, Name"

            def command = commands.join(';')
            log.debug "addNetworkInterface: ${command}"
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            log.debug "addNetworkInterface results: success=${out.success} exitCode=${out.exitCode} data=${out.data} error=${out.error}"
            rtn.success = out.success && out.exitCode == '0'
            if (rtn.success) {
                def nic = out.data instanceof List ? out.data.find { it } : out.data
                rtn.adapterId = nic?.ID?.toString()
                rtn.macAddress = nic?.MACAddress?.toString()
                rtn.slotId = nic?.SlotId
                if (!rtn.adapterId) {
                    rtn.success = false
                    rtn.error = 'Network adapter created but no adapter ID was returned'
                }
            } else {
                rtn.error = cleanPowerShellError(out.error) ?: out.msg ?: 'Failed to add network adapter'
            }
        } catch (e) {
            log.error "addNetworkInterface error: ${e}", e
            rtn.error = e.message
        }
        return rtn
    }

    /**
     * Removes a virtual network adapter from an existing VM.
     * @param opts scvmm connection opts
     * @param vmId the SCVMM VM ID
     * @param nicProps map with keys: adapterId (SCVMM adapter ID) and/or macAddress; the adapter is located by id
     *        first, falling back to MAC
     * @return map with success flag; on failure error carries the SCVMM message
     */
    def removeNetworkInterface(opts, vmId, Map nicProps = [:]) {
        log.debug("removeNetworkInterface: vmId: ${vmId}, nicProps: ${nicProps}")
        def rtn = [success: false]
        try {
            def adapterId = nicProps.adapterId
            def macAddress = nicProps.macAddress

            if (!adapterId && !macAddress) {
                rtn.error = 'No adapter identifier provided for NIC removal'
                log.error("removeNetworkInterface: ${rtn.error}")
                return rtn
            }

            def commands = []
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\""
            commands << "if (-not \$VM) { Write-Error \"Virtual machine ${vmId} not found\"; Exit 23 }"
            def adapterFilter = adapterId ? "\$_.ID -eq \"${adapterId}\"" : "\$_.MACAddress -eq \"${macAddress}\""
            commands << "\$VirtualNetworkAdapter = Get-SCVirtualNetworkAdapter -VMMServer localhost -VM \$VM | where { ${adapterFilter} } | Select-Object -First 1"
            commands << "if (-not \$VirtualNetworkAdapter) { Write-Error \"Network adapter not found\"; Exit 24 }"
            commands << "\$ignore = Remove-SCVirtualNetworkAdapter -VirtualNetworkAdapter \$VirtualNetworkAdapter"
            commands << "if (-not \$?) { Exit 27 }"
            commands << "\$true"

            def command = commands.join(';')
            log.debug "removeNetworkInterface: ${command}"
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            log.debug "removeNetworkInterface results: success=${out.success} exitCode=${out.exitCode} data=${out.data} error=${out.error}"
            rtn.success = out.success && out.exitCode == '0'
            if (!rtn.success) {
                rtn.error = cleanPowerShellError(out.error) ?: out.msg ?: 'Failed to remove network adapter'
            }
        } catch (e) {
            log.error "removeNetworkInterface error: ${e}", e
            rtn.error = e.message
        }
        return rtn
    }

    /**
     * MORPH-20363: applies a {@link CloneNicPlanner} plan to a clone that exists and is
     * still powered off: removes the copies the clone request dropped (located by slot on the clone) and creates
     * the NICs it added, binding an SCVMM pool NIC to the address core leased for it. A NIC SCVMM refuses is
     * reported in failedAdds rather than failing the clone; a copy that can't be removed is a warning.
     * @return [success, bound: [request index: clone adapter ID], adapters (the clone's adapters in slot order),
     *         failedAdds: [[index, error]], warnings, error]
     */
    Map applyCloneNicPlan(Map opts, String cloneVmId, Map plan) {
        Map rtn = [success: false, bound: [:], adapters: [], failedAdds: [], warnings: [], error: null]
        def current = getServerDetails(opts, cloneVmId)
        if (current?.success != true) {
            rtn.error = "Unable to read the clone's network adapters${current?.error ? ': ' + current.error : ''}".toString()
            log.error("applyCloneNicPlan: ${rtn.error}")
            return rtn
        }
        def removes = plan?.removes ?: []
        def adds = plan?.adds ?: []
        // The clone's copies keep the source's slots, so a copied adapter is found by the slot it was planned on
        Map bySlot = cloneAdapters(current).collectEntries { [(CloneNicPlanner.slotNumber(it.SlotId)): it] }
        for (Map update in (plan?.updates ?: [])) {
            def adapter = bySlot[update.slotId as Integer]
            if (adapter?.ID) {
                rtn.bound[update.index as Integer] = adapter.ID.toString()
            }
        }
        if (removes) {
            for (Map remove in removes) {
                def adapter = bySlot[remove.slotId as Integer]
                def result = adapter ? removeNetworkInterface(opts, cloneVmId, [adapterId: adapter.ID]) : [success: false, error: "no adapter in slot ${remove.slotId}"]
                log.info("applyCloneNicPlan: removed clone copy of source adapter ${remove.adapterId} (slot ${remove.slotId}): ${result?.success}")
                if (result?.success != true) {
                    rtn.warnings << "A network adapter removed from the clone request (slot ${remove.slotId}) is still attached to the VM, disconnected: ${result?.error ?: 'SCVMM did not confirm the removal'}. Remove it from the VM in SCVMM.".toString()
                }
            }
        }
        for (Map add in adds) {
            Map nic = add.nic as Map
            def added = addNetworkInterface(opts, cloneVmId, [networkExternalId: nic.networkExternalId, subnetExternalId: nic.subnetExternalId,
                                                               vlanEnabled: nic.vlanEnabled, vlanId: nic.vlanId])
            if (added?.success != true) {
                log.warn("applyCloneNicPlan: unable to add network interface ${add.index} on ${nic.networkExternalId}: ${added?.error}")
                rtn.failedAdds << [index: add.index, error: added?.error ?: 'SCVMM did not create the network adapter']
                continue
            }
            if (nic.poolBound) {
                def bound = updateNetworkInterface(opts, cloneVmId, [adapterId: added.adapterId, macAddress: added.macAddress, networkExternalId: nic.networkExternalId,
                                                                     subnetExternalId: nic.subnetExternalId, vlanEnabled: nic.vlanEnabled, vlanId: nic.vlanId,
                                                                     ipv4AddressType: 'Static', ipAddress: nic.ipAddress, poolExternalId: nic.poolExternalId])
                if (bound?.success != true) {
                    log.warn("applyCloneNicPlan: unable to bind ${nic.ipAddress} to added adapter ${added.adapterId}: ${bound?.error}; removing it")
                    def rollback = removeNetworkInterface(opts, cloneVmId, [adapterId: added.adapterId, macAddress: added.macAddress])
                    if (rollback?.success != true) {
                        rtn.warnings << "A network adapter that could not get its address ${nic.ipAddress} is still attached to the VM: ${rollback?.error ?: 'SCVMM did not confirm the removal'}. Remove it from the VM in SCVMM.".toString()
                    }
                    rtn.failedAdds << [index: add.index, error: "unable to assign ${nic.ipAddress}: ${bound?.error ?: 'unknown error'}".toString()]
                    continue
                }
            }
            rtn.bound[add.index as Integer] = added.adapterId?.toString()
        }
        if (removes || adds) {
            current = getServerDetails(opts, cloneVmId)
            if (current?.success != true) {
                rtn.error = "Unable to read the clone's network adapters${current?.error ? ': ' + current.error : ''}".toString()
                log.error("applyCloneNicPlan: ${rtn.error}")
                return rtn
            }
        }
        rtn.adapters = cloneAdapters(current)
        rtn.success = true
        return rtn
    }

    private static List<Map> cloneAdapters(Map serverDetails) {
        def adapters = serverDetails?.server?.NetworkAdapters
        List<Map> list = adapters == null ? [] : (adapters instanceof Map ? [adapters] : adapters as List) as List<Map>
        return list.sort(false) { a, b -> CloneNicPlanner.slotNumber(a.SlotId) <=> CloneNicPlanner.slotNumber(b.SlotId) }
    }

    def cleanData(data, ignoreString = null) {
        def rtn = ''
        if(data){
            def lines = data.tokenize('\n')
            lines = lines?.findAll { it?.trim()?.length() > 1 }
            if (lines?.size() > 0) {
                lines?.each { line ->
                    def trimLine = line.trim()
                    if (rtn == null && ignoreString == null || trimLine != ignoreString)
                        rtn = trimLine
                }
            }
        }
        return rtn
    }

    def getMapScvmmOsType(searchFor, findByKey = true, defaultOsType = null) {
        def SCVMM_OS_TYPE_MAP = [
                '64-bit edition of Windows 10'                       : 'windows.10.64',
                '64-bit edition of Windows 7'                        : 'windows.7.64',
                '64-bit edition of Windows 8'                        : 'windows.8.64',
                '64-bit edition of Windows 8.1'                      : 'windows.8.64',
                '64-bit edition of Windows Server 2008 Datacenter'   : 'windows.server.2008',
                '64-bit edition of Windows Server 2008 Enterprise'   : 'windows.server.2008',
                '64-bit edition of Windows Server 2008 R2 Datacenter': 'windows.server.2008.r2',
                '64-bit edition of Windows Server 2008 R2 Enterprise': 'windows.server.2008.r2',
                '64-bit edition of Windows Server 2008 R2 Standard'  : 'windows.server.2008.r2',
                '64-bit edition of Windows Server 2008 Standard'     : 'windows.server.2008',
                '64-bit edition of Windows Server 2012 Datacenter'   : 'windows.server.2012',
                '64-bit edition of Windows Server 2012 Essentials'   : 'windows.server.2012',
                '64-bit edition of Windows Server 2012 Standard'     : 'windows.server.2012',
                '64-bit edition of Windows Vista'                    : 'windows',
                '64-bit edition of Windows Web Server 2008'          : 'windows.server.2008',
                '64-bit edition of Windows Web Server 2008 R2'       : 'windows.server.2008.r2',
                'CentOS Linux 5 (32 bit)'                            : 'cent',
                'CentOS Linux 5 (64 bit)'                            : 'cent',
                'CentOS Linux 6 (32 bit)'                            : 'cent.6',
                'CentOS Linux 6 (64 bit)'                            : 'cent.6.64',
                'CentOS Linux 7 (64 bit)'                            : 'cent.7.64',
                'Debian GNU/Linux 7 (32 bit)'                        : 'debian.7',
                'Debian GNU/Linux 7 (64 bit)'                        : 'debian.6.64',
                'Debian GNU/Linux 8 (32 bit)'                        : 'debian.8',
                'Debian GNU/Linux 8 (64 bit)'                        : 'debian.8.64',
                'None'                                               : 'other',
                'Novell NetWare 5.1'                                 : 'other',
                'Novell NetWare 6.x'                                 : 'other',
                'Open Enterprise Server'                             : 'other',
                'Oracle Linux 5 (32 bit)'                            : 'oracle.32',
                'Oracle Linux 5 (64 bit)'                            : 'oracle.linux.64',
                'Oracle Linux 6 (32 bit)'                            : 'oracle.32',
                'Oracle Linux 6 (64 bit)'                            : 'oracle.linux.64',
                'Oracle Linux 7 (64 bit)'                            : 'oracle.linux.64',
                'Other (32 bit)'                                     : 'other.32',
                'Other (64 bit)'                                     : 'other.64',
                'Other Linux (32 bit)'                               : 'linux.32',
                'Other Linux (64 bit)'                               : 'linux.64',
                'Red Hat Enterprise Linux 2'                         : 'redhat',
                'Red Hat Enterprise Linux 3'                         : 'redhat',
                'Red Hat Enterprise Linux 3 (64 bit)'                : 'redhat',
                'Red Hat Enterprise Linux 4'                         : 'redhat',
                'Red Hat Enterprise Linux 4 (64 bit)'                : 'redhat',
                'Red Hat Enterprise Linux 5'                         : 'redhat',
                'Red Hat Enterprise Linux 5 (64 bit)'                : 'redhat',
                'Red Hat Enterprise Linux 6'                         : 'redhat.6',
                'Red Hat Enterprise Linux 6 (64 bit)'                : 'redhat.64',
                'Red Hat Enterprise Linux 7 (64 bit)'                : 'redhat.7.64',
                'Sun Solaris 10 (32 bit)'                            : 'linux.32',
                'Sun Solaris 10 (64 bit)'                            : 'linux.64',
                'Suse Linux Enterprise Server 10 (32 bit)'           : 'suse',
                'Suse Linux Enterprise Server 10 (64 bit)'           : 'suse',
                'Suse Linux Enterprise Server 11 (32 bit)'           : 'suse',
                'Suse Linux Enterprise Server 11 (64 bit)'           : 'suse',
                'Suse Linux Enterprise Server 12 (64 bit)'           : 'suse.12.64',
                'Suse Linux Enterprise Server 9 (32 bit)'            : 'suse',
                'Suse Linux Enterprise Server 9 (64 bit)'            : 'suse',
                'Ubuntu Linux (32 bit)'                              : 'ubuntu',
                'Ubuntu Linux (64 bit)'                              : 'ubuntu.64',
                'Ubuntu Linux 12.04 (32 bit)'                        : 'ubuntu.12.04',
                'Ubuntu Linux 12.04 (64 bit)'                        : 'ubuntu.12.04.64',
                'Ubuntu Linux 14.04 (32 bit)'                        : 'ubuntu.14.04',
                'Ubuntu Linux 14.04 (64 bit)'                        : 'ubuntu.14.04.64',
                'Ubuntu Linux 16.04 (32 bit)'                        : 'ubuntu',
                'Ubuntu Linux 16.04 (64 bit)'                        : 'ubuntu.64',
                'Ubuntu Linux 20.04 (32 bit)'                        : 'ubuntu.20.04',
                'Ubuntu Linux 20.04 (64 bit)'                        : 'ubuntu.20.04.64',
                'Ubuntu Linux 24.04 (32 bit)'                        : 'ubuntu.24.04',
                'Ubuntu Linux 24.04 (64 bit)'                        : 'ubuntu.24.04.64',
                'Windows 10'                                         : 'windows.10',
                'Windows 2000 Advanced Server'                       : 'windows',
                'Windows 2000 Server'                                : 'windows',
                'Windows 7'                                          : 'windows.7',
                'Windows 8'                                          : 'windows.8',
                'Windows 8.1'                                        : 'windows.8',
                'Windows NT Server 4.0'                              : 'windows',
                'Windows Server 2003 Datacenter Edition (32-bit x86)': 'windows',
                'Windows Server 2003 Datacenter x64 Edition'         : 'windows',
                'Windows Server 2003 Enterprise Edition (32-bit x86)': 'windows',
                'Windows Server 2003 Enterprise x64 Edition'         : 'windows',
                'Windows Server 2003 Standard Edition (32-bit x86)'  : 'windows',
                'Windows Server 2003 Standard x64 Edition'           : 'windows',
                'Windows Server 2003 Web Edition'                    : 'windows',
                'Windows Server 2008 Datacenter 32-Bit'              : 'windows.server.2008',
                'Windows Server 2008 Enterprise 32-Bit'              : 'windows.server.2008',
                'Windows Server 2008 Standard 32-Bit'                : 'windows.server.2008',
                'Windows Server 2012 R2 Datacenter'                  : 'windows.server.2012',
                'Windows Server 2012 R2 Essentials'                  : 'windows.server.2012',
                'Windows Server 2012 R2 Standard'                    : 'windows.server.2012',
                'Windows Server 2016 Datacenter'                     : 'windows.server.2016',
                'Windows Server 2016 Essentials'                     : 'windows.server.2016',
                'Windows Server 2016 Standard'                       : 'windows.server.2016',
                'Windows Server 2019 Datacenter'                     : 'windows.server.2019',
                'Windows Server 2019 Essentials'                     : 'windows.server.2019',
                'Windows Server 2019 Standard'                       : 'windows.server.2019',
                'Windows Server 2022 Datacenter'                     : 'windows.server.2022.dc.core',
                'Windows Server 2022 Standard'                       : 'windows.server.2022.std.core',
                'Windows Server 2025 Datacenter'                     : 'windows.server.2025',
                'Windows Server 2025 Essentials'                     : 'windows.server.2025',
                'Windows Server 2025 Standard'                       : 'windows.server.2025',
                'Windows Small Business Server 2003'                 : 'windows',
                'Windows Vista'                                      : 'windows',
                'Windows Web Server 2008'                            : 'windows.8',
                'Windows XP 64-Bit Edition'                          : 'windows',
                'Windows XP Professional'                            : 'windows',
                ''                                                   : 'other'
        ]

        if (findByKey) {
            return SCVMM_OS_TYPE_MAP[searchFor] ?: SCVMM_OS_TYPE_MAP[defaultOsType] ?: 'other'
        } else {
            // Passed in the value... find the key
            def found = SCVMM_OS_TYPE_MAP.find { k, v -> v == searchFor }
            return found?.key
        }
    }

    def findImage(opts, imageName) {
        def rtn = [success: false, imageExists: false]
        def zoneRoot = opts.zoneRoot ?: defaultRoot
        def imageFolder = formatImageFolder(imageName)
        def imageFolderPath = "${zoneRoot}\\images\\${imageFolder}"
        def command = "(Get-ChildItem -File \"${imageFolderPath}\").FullName"
        log.debug("findImage command: ${command}")
        def out = executeCommand(command, opts)
        log.debug("findImage: ${out.data}")
        rtn.success = out.success
        if (out.data?.length() > 0) {
            rtn.imageExists = true
            rtn.imageName = out.data.trim()
        }
        return rtn
    }

    def deleteImage(opts, imageName) {
        def rtn = [success: false, imageExists: false]
        def zoneRoot = opts.zoneRoot ?: defaultRoot
        def imageFolder = formatImageFolder(imageName)
        def imageFolderPath = "${zoneRoot}\\images\\${imageFolder}"
        def command = "Remove-Item -LiteralPath \"${imageFolderPath}\" -Recurse -Force"
        log.debug("deleteImage command: ${command}")
        def out = wrapExecuteCommand(generateCommandString(command), opts)
        log.debug("deleteImage: ${out.data}")
        rtn.success = out.success
        return rtn
    }

    def transferImage(opts, cloudFiles, imageName) {
        def rtn = [success: false, results: []]
        CloudFile metadataFile = (CloudFile) cloudFiles?.find { cloudFile -> cloudFile.name == 'metadata.json' }
        List<CloudFile> vhdFiles = cloudFiles?.findAll { cloudFile -> cloudFile.name.indexOf(".morpkg") == -1 && (cloudFile.name.indexOf('.vhd') > -1 || cloudFile.name.indexOf('.vhdx')) && cloudFile.name.endsWith("/") == false }
        log.debug("vhdFiles: ${vhdFiles}")
        def zoneRoot = opts.zoneRoot ?: defaultRoot
        def imageFolderName = formatImageFolder(imageName)
        List<Map> fileList = []
        def tgtFolder = "${zoneRoot}\\images\\${imageFolderName}"
        opts.targetImageFolder = tgtFolder
        def cachePath = opts.cachePath
        def command = "\$ignore = mkdir \"${tgtFolder}\""
        log.debug("command: ${command}")
        def dirResults = wrapExecuteCommand(generateCommandString(command), opts)

        if (metadataFile) {
            fileList << [inputStream: metadataFile.inputStream, contentLength: metadataFile.contentLength, targetPath: "${tgtFolder}\\metadata.json".toString(), copyRequestFileName: "metadata.json"]
        }
        vhdFiles.each { CloudFile vhdFile ->
            def imageFileName = extractImageFileName(vhdFile.name)
            def filename = extractFileName(vhdFile.name)
            fileList << [inputStream: vhdFile.inputStream, contentLength: vhdFile.getContentLength(), targetPath: "${tgtFolder}\\${imageFileName}".toString(), copyRequestFileName: filename]
        }
        fileList.each { Map fileItem ->
            Long contentLength = (Long) fileItem.contentLength
            def fileResults = morpheusContext.services.fileCopy.copyToServer(opts.hypervisor, fileItem.copyRequestFileName, fileItem.targetPath, fileItem.inputStream, contentLength, null, true)
            rtn.success = fileResults.success
        }

        return rtn
    }

    def snapshotServer(opts, vmId) {
        def rtn = [success: false]
        try {
            def snapshotId = opts.snapshotId ?: "${vmId}.${System.currentTimeMillis()}"
            def command = "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\"; \$ignore = New-SCVMCheckpoint -VM \$VM -Name \"${snapshotId}\""
            def out = wrapExecuteCommand(generateCommandString(command), opts)
            rtn.success = out.success && out.exitCode == '0'
            rtn.snapshotId = snapshotId
            log.debug("snapshot server: ${out}")
        } catch (e) {
            log.error("snapshotServer error: ${e}")
        }

        return rtn
    }

    def deleteSnapshot(opts, vmId, snapshotId) {
        def rtn = [success: false]
        try {
            def commands = []
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\""
            commands << "\$Checkpoint = Get-SCVMCheckpoint -VM \$VM | where {\$_.Name -like \"${snapshotId}\"}"
            commands << "\$ignore = Remove-SCVMCheckpoint -VMCheckpoint \$Checkpoint"
            def out = wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
            rtn.success = out.success && out.exitCode == '0'
            rtn.snapshotId = snapshotId
            log.debug("delete snapshot: ${out}")
        } catch (e) {
            log.error("deleteSnapshot error: ${e}")
        }

        return rtn
    }

    def restoreServer(opts, vmId, snapshotId) {
        def rtn = [success: false]
        try {
            def commands = []
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${vmId}\""
            commands << "\$Checkpoint = Get-SCVMCheckpoint -VM \$VM | where {\$_.Name -like \"${snapshotId}\"}"
            commands << "Restore-SCVMCheckpoint -VMCheckpoint \$Checkpoint"
            def out = wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
            rtn.success = out.success && out.exitCode == '0'
            log.debug("restore server: ${out}")
        } catch (e) {
            log.error("restoreServer error: ${e}")
        }

        return rtn
    }

    def changeVolumeTypeForClonedBootDisk(opts, originalVMId, newVMId) {
        def rtn = [success: false]
        try {
            def commands = []
            commands << "\$ClonedVM = Get-SCVirtualMachine -VMMServer localhost -ID \"$originalVMId\""
            commands << "\$OriginalBootDisk = Get-SCVirtualDiskDrive -VMMServer localhost -VM \$ClonedVM | where {\$_.VolumeType -eq \"BootAndSystem\"}"
            commands << "\$NewVM = Get-SCVirtualMachine -VMMServer localhost -ID \"$newVMId\""
            commands << "\$ClonedBootDisk = Get-SCVirtualDiskDrive -VMMServer localhost -VM \$NewVM | where {\$_.VirtualHardDisk -like [io.path]::GetFileNameWithoutExtension(\$OriginalBootDisk.VirtualHardDisk)}"
            commands << "Set-SCVirtualDiskDrive -VirtualDiskDrive \$ClonedBootDisk -VolumeType BootAndSystem"

            def out = wrapExecuteCommand(generateCommandString(commands.join(';')), opts)
            rtn.success = out.success && out.exitCode == '0'
            log.debug("changeVolumeTypeForClonedBootDisk: ${out}")
        } catch (e) {
            log.error("changeVolumeTypeForClonedBootDisk error: ${e}")
        }

        return rtn
    }

    /**
     * Whether a marshalled interface map wants static addressing. Prefers the interface's own
     * doStatic/networkType; falls back to the supplied default only when the map declares neither.
     */
    protected static boolean interfaceIsStatic(Map networkInterface, fallback) {
        if (networkInterface?.doStatic != null) {
            return networkInterface.doStatic as boolean
        }
        if (networkInterface?.networkType) {
            return networkInterface.networkType == 'static'
        }
        return fallback as boolean
    }

    // TODO needs more error handling
    def buildCreateServerCommands(opts) {
        log.debug "buildCreateServerCommands: ${opts}"
        def rtn = [launchCommand: null, hardwareProfileName: '', templateName: '']
        def commands = []

        def hardwareGuid = UUID.randomUUID().toString()
        def networkConfig = opts.networkConfig
        def scvmmCapabilityProfile = opts.scvmmCapabilityProfile
        def scvmmGeneration = opts.scvmmGeneration ?: 'generation1'
        def hardwareProfileName = "Profile${UUID.randomUUID().toString()}"
        def maxCores = opts.maxCores
        def memoryMB = (int) opts.memory.div(ComputeUtility.ONE_MEGABYTE)
        def minDynamicMemoryMB = opts.minDynamicMemory ? (int) opts.minDynamicMemory.div(ComputeUtility.ONE_MEGABYTE) : null
        def maxDynamicMemoryMB = opts.maxDynamicMemory ? (int) opts.maxDynamicMemory.div(ComputeUtility.ONE_MEGABYTE) : null
        def zone = opts.zone
        def cloneVMId = opts.cloneVMId
        def vmId = opts.vmId
        def imageId = opts.imageId
        def templateName = "Temporary Morpheus Template ${UUID.randomUUID().toString()}"
        def dataDisks = opts.dataDisks
        def hostExternalId = opts.hostExternalId
        def volumePath = opts.volumePath
        def highlyAvailable = opts.highlyAvailable
        def isSyncdImage = opts.isSyncdImage
        def diskExternalIdMappings = opts.diskExternalIdMappings
        def isSysprep = opts.isSysprep
        def unattendPath = opts.unattendPath
        def OSName = opts.OSName
        def isTemplate = opts.isTemplate
        def templateId = opts.templateId
        def deployingToCloud = opts.zone.regionCode ? true : false
        def volumePaths = (opts.volumePaths && opts.volumePaths?.size() == 1 + dataDisks?.size()) ? opts.volumePaths : null

        // Static v DHCP. The appliance marks networkConfig.doStatic deprecated and leaves it false;
        // the authoritative per-NIC mode lives on the interface map.
        def primaryInterface = networkConfig?.primaryInterface
        def doStatic = interfaceIsStatic(primaryInterface, networkConfig?.doStatic)
        def doPool = doStatic && primaryInterface?.poolType == 'scvmm'
        def ipAddress = primaryInterface?.ipAddress
        def poolId = primaryInterface?.networkPool?.externalId
        log.info("buildCreateServerCommands: primary NIC doStatic=${doStatic}, poolType=${primaryInterface?.poolType}, " +
                "doPool=${doPool}, poolId=${poolId}, ipAddress=${ipAddress}")
        def vlanEnabled = networkConfig.primaryInterface?.vlanId > 0
        def vlanId = networkConfig.primaryInterface?.vlanId
        // network may be a vlan network... therefore, the externalId includes the VLAN id.. need to remove it
        def networkExternalId = networkConfig.primaryInterface.network.externalId?.take(36)
        def subnetExternalId = networkConfig.primaryInterface.subnet?.externalId?.take(36)

        if (isTemplate && templateId) {
            commands << "\$template = Get-SCVMTemplate -VMMServer localhost | where {\$_.ID -eq \"$templateId\"}"
        }
        // mac settings
        def hasMACAddress = false
        if (doStatic && doPool) {  // This seems weird.. why does the static networking affect the MAC setting?
            hasMACAddress = true
            commands << "\$MACAddress = \"00:00:00:00:00:00\""
            commands << "\$MACAddressType = \"Static\""
        } else if (isTemplate && templateId) {
            // Fetch the MAC settings from the template
            commands << "\$MACAddressTypeSetting = If (-not ([string]::IsNullOrEmpty(\$template.VirtualNetworkAdapters.MACAddressType))) { \$template.VirtualNetworkAdapters.MACAddressType} Else { \"Dynamic\" }"

            commands << "if( \$MACAddressTypeSetting -eq \"Static\") { \$MACAddress = \"00:00:00:00:00:00\"; \$MACAddressType = \"Static\"; }"

            commands << "if( \$MACAddressTypeSetting -eq \"Dynamic\") { \$MACAddress = \"\"; \$MACAddressType = \"Dynamic\"; }"
        } else {
            commands << "\$MACAddress = \"\""
            commands << "\$MACAddressType = \"Dynamic\""
        }

        commands << "\$ignore = New-SCVirtualScsiAdapter -VMMServer localhost -JobGroup $hardwareGuid -AdapterID 7 -ShareVirtualScsiAdapter \$false -ScsiControllerType DefaultTypeNoType"
        commands << "\$VMNetwork = Get-SCVMNetwork -VMMServer localhost -ID \"${networkExternalId}\""
        if (subnetExternalId) {
            commands << "\$VMSubnet = Get-SCVMSubnet -VMMServer localhost -ID \"${subnetExternalId}\""
        }
        commands << "If (-not ([string]::IsNullOrEmpty(\$MACAddress))) {"
        commands << "\$ignore = New-SCVirtualNetworkAdapter -VMMServer localhost -JobGroup $hardwareGuid -MACAddress \$MACAddress -MACAddressType \$MACAddressType -VLanEnabled ${vlanEnabled ? "\$true" : "\$false"} ${vlanEnabled ? "-VLanID ${vlanId}" : ''} -Synthetic -EnableVMNetworkOptimization \$false -EnableMACAddressSpoofing \$false -EnableGuestIPNetworkVirtualizationUpdates \$false -IPv4AddressType ${doStatic && doPool ? 'Static' : 'Dynamic'} -IPv6AddressType Dynamic ${subnetExternalId ? '-VMSubnet \$VMSubnet' : ''} -VMNetwork \$VMNetwork"
        commands << "} else {"
        commands << "\$ignore = New-SCVirtualNetworkAdapter -VMMServer localhost -JobGroup $hardwareGuid -MACAddressType \$MACAddressType -VLanEnabled ${vlanEnabled ? "\$true" : "\$false"} ${vlanEnabled ? "-VLanID ${vlanId}" : ''} -Synthetic -EnableVMNetworkOptimization \$false -EnableMACAddressSpoofing \$false -EnableGuestIPNetworkVirtualizationUpdates \$false -IPv4AddressType ${doStatic && doPool ? 'Static' : 'Dynamic'} -IPv6AddressType Dynamic ${subnetExternalId ? '-VMSubnet \$VMSubnet' : ''} -VMNetwork \$VMNetwork"
        commands << "}"

        // Additional (secondary) network interfaces. Only for fresh provisioning - clones inherit
        // their adapters from the source VM and reconfigure them below. Each extra interface is
        // attached to the same hardware profile via the shared JobGroup, mirroring the primary NIC.
        // Adapters are created in order (primary first), so the adapter configuration index on the
        // resulting VM configuration is tracked here for the static pool IP assignment further down.
        def extraPoolInterfaces = []
        def createdAdapterCount = 1
        if (!cloneVMId) {
            (networkConfig?.extraInterfaces ?: []).eachWithIndex { extraInterface, extraIndex ->
                def extraNetworkExternalId = extraInterface?.network?.externalId?.take(36)
                if (!extraNetworkExternalId) {
                    return
                }
                def extraSubnetExternalId = extraInterface?.subnet?.externalId?.take(36)
                def extraIpAddress = extraInterface?.ipAddress
                def extraPoolId = extraInterface?.networkPool?.externalId
                // Each NIC carries its own static/dhcp mode; networkConfig.doStatic only reflects the primary NIC.
                def extraDoStatic = interfaceIsStatic(extraInterface, doStatic)
                def extraDoPool = (extraDoStatic && extraInterface?.poolType == 'scvmm' && extraIpAddress && extraPoolId) as boolean
                log.info("buildCreateServerCommands: extra NIC ${extraIndex} (${extraInterface?.name}) doStatic=${extraDoStatic}, " +
                        "poolType=${extraInterface?.poolType}, doPool=${extraDoPool}, poolId=${extraPoolId}, ipAddress=${extraIpAddress}")
                if (extraDoPool) {
                    extraPoolInterfaces << [index: extraIndex, adapterIndex: createdAdapterCount, ipAddress: extraIpAddress, poolId: extraPoolId]
                }
                createdAdapterCount++
                def extraVlanEnabled = (extraInterface?.vlanId ?: 0) > 0
                def extraVlanId = extraInterface?.vlanId
                def netVar = "\$VMNetworkExtra${extraIndex}"
                def subnetVar = "\$VMSubnetExtra${extraIndex}"
                def macVar = "\$MACAddressExtra${extraIndex}"
                def macTypeVar = "\$MACAddressTypeExtra${extraIndex}"
                if (extraDoPool) {
                    commands << "${macVar} = \"00:00:00:00:00:00\""
                    commands << "${macTypeVar} = \"Static\""
                } else {
                    commands << "${macVar} = \"\""
                    commands << "${macTypeVar} = \"Dynamic\""
                }
                commands << "${netVar} = Get-SCVMNetwork -VMMServer localhost -ID \"${extraNetworkExternalId}\""
                if (extraSubnetExternalId) {
                    commands << "${subnetVar} = Get-SCVMSubnet -VMMServer localhost -ID \"${extraSubnetExternalId}\""
                }
                commands << "If (-not ([string]::IsNullOrEmpty(${macVar}))) {"
                commands << "\$ignore = New-SCVirtualNetworkAdapter -VMMServer localhost -JobGroup $hardwareGuid -MACAddress ${macVar} -MACAddressType ${macTypeVar} -VLanEnabled ${extraVlanEnabled ? "\$true" : "\$false"} ${extraVlanEnabled ? "-VLanID ${extraVlanId}" : ''} -Synthetic -EnableVMNetworkOptimization \$false -EnableMACAddressSpoofing \$false -EnableGuestIPNetworkVirtualizationUpdates \$false -IPv4AddressType ${extraDoPool ? 'Static' : 'Dynamic'} -IPv6AddressType Dynamic ${extraSubnetExternalId ? "-VMSubnet ${subnetVar}" : ''} -VMNetwork ${netVar}"
                commands << "} else {"
                commands << "\$ignore = New-SCVirtualNetworkAdapter -VMMServer localhost -JobGroup $hardwareGuid -MACAddressType ${macTypeVar} -VLanEnabled ${extraVlanEnabled ? "\$true" : "\$false"} ${extraVlanEnabled ? "-VLanID ${extraVlanId}" : ''} -Synthetic -EnableVMNetworkOptimization \$false -EnableMACAddressSpoofing \$false -EnableGuestIPNetworkVirtualizationUpdates \$false -IPv4AddressType ${extraDoPool ? 'Static' : 'Dynamic'} -IPv6AddressType Dynamic ${extraSubnetExternalId ? "-VMSubnet ${subnetVar}" : ''} -VMNetwork ${netVar}"
                commands << "}"
            }
        }

        if (scvmmCapabilityProfile) {
            commands << "\$CapabilityProfile = Get-SCCapabilityProfile -VMMServer localhost | where {\$_.Name -eq \"${scvmmCapabilityProfile?.trim()}\"}"
        }

        // Generation
        def generationNumber = !scvmmGeneration || scvmmGeneration == 'generation1' ? '1' : '2'
        if (isTemplate && templateId) {
            // Copying all of the hardware profiles from the existing template over
            commands << "\$CPUExpectedUtilizationPercent = If (-not ([string]::IsNullOrEmpty(\$template.CPUExpectedUtilizationPercent))) {\$template.CPUExpectedUtilizationPercent} Else { 20 }"
            commands << "\$DiskIops = If (-not ([string]::IsNullOrEmpty(\$template.DiskIops))) {\$template.DiskIops} Else { 0 }"
            commands << "\$CPUMaximumPercent = If (-not ([string]::IsNullOrEmpty(\$template.CPUMaximumPercent))) {\$template.CPUMaximumPercent} Else { 100 }"
            commands << "\$NetworkUtilizationMbps = If (-not ([string]::IsNullOrEmpty(\$template.NetworkUtilizationMbps))) {\$template.NetworkUtilizationMbps} Else { 0 }"
            commands << "\$CPURelativeWeight = If (-not ([string]::IsNullOrEmpty(\$template.CPURelativeWeight))) {\$template.CPURelativeWeight} Else { 100 }"
            commands << "\$DynamicMemoryEnabled = If (-not ([string]::IsNullOrEmpty(\$template.DynamicMemoryEnabled))) {\$template.DynamicMemoryEnabled} Else { \$false }"
            commands << "\$MemoryWeight = If (-not ([string]::IsNullOrEmpty(\$template.MemoryWeight))) {\$template.MemoryWeight} Else { 5000 }"
            commands << "\$VirtualVideoAdapterEnabled = If (-not ([string]::IsNullOrEmpty(\$template.VirtualVideoAdapterEnabled))) {\$template.VirtualVideoAdapterEnabled} Else { \$false }"
            commands << "\$CPUReserve = If (-not ([string]::IsNullOrEmpty(\$template.CPUReserve))) {\$template.CPUReserve} Else { 0 }"
            commands << "\$NumaIsolationRequired = If (-not ([string]::IsNullOrEmpty(\$template.NumaIsolationRequired))) {\$template.NumaIsolationRequired} Else { \$false }"
            commands << "\$DRProtectionRequired = If (-not ([string]::IsNullOrEmpty(\$template.DRProtectionRequired))) {\$template.DRProtectionRequired} Else { \$false }"
            commands << "\$CPULimitForMigration = If (-not ([string]::IsNullOrEmpty(\$template.LimitCPUForMigration))) {\$template.LimitCPUForMigration} Else { \$false }"
            commands << "\$CPULimitFunctionality = If (-not ([string]::IsNullOrEmpty(\$template.CPULimitFunctionality))) {\$template.CPULimitFunctionality} Else { \$false }"

            commands << "\$ignore = New-SCHardwareProfile -VMMServer localhost -Name \"$hardwareProfileName\" -Description \"Morpheus created profile\" -CPUCount ${maxCores} -MemoryMB ${memoryMB} -DynamicMemoryEnabled \$DynamicMemoryEnabled -MemoryWeight \$MemoryWeight -VirtualVideoAdapterEnabled \$VirtualVideoAdapterEnabled -CPUExpectedUtilizationPercent \$CPUExpectedUtilizationPercent -DiskIops \$DiskIops -CPUMaximumPercent \$CPUMaximumPercent -CPUReserve \$CPUReserve -NumaIsolationRequired \$NumaIsolationRequired -NetworkUtilizationMbps \$NetworkUtilizationMbps -CPURelativeWeight \$CPURelativeWeight -HighlyAvailable ${highlyAvailable ? '\$true' : '\$false'} -DRProtectionRequired \$DRProtectionRequired -CPULimitFunctionality \$CPULimitFunctionality -CPULimitForMigration \$CPULimitForMigration -CheckpointType Production ${scvmmCapabilityProfile ? '-CapabilityProfile \$CapabilityProfile' : ''} -Generation $generationNumber -JobGroup $hardwareGuid"
            commands << "\$HardwareProfile = Get-SCHardwareProfile -VMMServer localhost | where {\$_.Name -eq \"$hardwareProfileName\"}"

            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.HAVMPriority))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -HAVMPriority \$template.HAVMPriority}"

            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.ReplicationGroup))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -ReplicationGroup \$template.ReplicationGroup}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.SecureBootEnabled))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -SecureBootEnabled \$template.SecureBootEnabled}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.NumLock))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -NumLock \$template.NumLock}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.Owner))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -Owner \$template.Owner}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.UserRole))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -UserRole \$template.UserRole}"
            commands << "if( \$DynamicMemoryEnabled -eq \$True) {"
            // We have 3 memories to deal with... startup, min, and max
            // SCVMMM blows up if we are adjusting values and the startup memory is less than the min memory, or the max memory is less than the startup memory, etc.. ugh
            commands << "\$startupMemory = ${memoryMB}; If (\$template.Memory -gt ${memoryMB}) { \$startupMemory = \$template.Memory };"
            if (minDynamicMemoryMB) {
                commands << "\$minimumDynamicMemory = ${minDynamicMemoryMB}; If (\$startupMemory -gt \$minimumDynamicMemory) { \$minimumDynamicMemory = \$startupMemory };"
            } else {
                commands << "\$minimumDynamicMemory = \$template.DynamicMemoryMinimumMB; If (\$startupMemory -gt \$minimumDynamicMemory) { \$minimumDynamicMemory = \$startupMemory };"
            }
            if (maxDynamicMemoryMB) {
                commands << "\$maximumDynamicMemory = ${maxDynamicMemoryMB}; If (\$startupMemory -gt \$maximumDynamicMemory) { \$maximumDynamicMemory = \$startupMemory };"
            } else {
                commands << "\$maximumDynamicMemory = \$template.DynamicMemoryMaximumMB; If (\$startupMemory -gt \$maximumDynamicMemory) { \$maximumDynamicMemory = \$startupMemory };"
            }
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.Memory))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -MemoryMB \$startupMemory}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.DynamicMemoryMaximumMB))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -DynamicMemoryMinimumMB \$minimumDynamicMemory}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.DynamicMemoryMaximumMB))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -DynamicMemoryMaximumMB \$maximumDynamicMemory}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.DynamicMemoryBufferPercentage))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -DynamicMemoryBufferPercentage \$template.DynamicMemoryBufferPercentage}"
            commands << "}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.MonitorMaximumCount))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -MonitorMaximumCount \$template.MonitorMaximumCount}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.MonitorMaximumResolution))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -MonitorMaximumResolution \$template.MonitorMaximumResolution}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.RecoveryPointObjective))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -RecoveryPointObjective \$template.RecoveryPointObjective}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.ProtectionProvider))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -ProtectionProvider \$template.ProtectionProvider}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.BootOrder))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -BootOrder \$template.BootOrder}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.FirstBootDevice)) -and @('CD','PXE','SCSI') -contains \$template.FirstBootDevice) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -FirstBootDevice \$template.FirstBootDevice; Write-Output \"FirstBootDevice set successfully to: \$(\$template.FirstBootDevice)\" }"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.SecureBootTemplate))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -SecureBootTemplate \$template.SecureBootTemplate}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.CPUType))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -CPUType \$template.CPUType}"
            commands << "if( \$NumaIsolationRequired -eq \$True) {"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.CPUPerVirtualNumaNodeMaximum))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -CPUPerVirtualNumaNodeMaximum \$template.CPUPerVirtualNumaNodeMaximum}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.MemoryPerVirtualNumaNodeMaximumMB))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -MemoryPerVirtualNumaNodeMaximumMB \$template.MemoryPerVirtualNumaNodeMaximumMB}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.VirtualNumaNodesPerSocketMaximum))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -VirtualNumaNodesPerSocketMaximum \$template.VirtualNumaNodesPerSocketMaximum}"
            commands << "}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.AutomaticCriticalErrorAction))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -AutomaticCriticalErrorAction \$template.AutomaticCriticalErrorAction}"
            commands << "\$ignore = If (-not ([string]::IsNullOrEmpty(\$template.AutomaticCriticalErrorActionTimeout))) { Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -AutomaticCriticalErrorActionTimeout \$template.AutomaticCriticalErrorActionTimeout}"
        } else {
            commands << "\$ignore = New-SCHardwareProfile -VMMServer localhost -Name \"$hardwareProfileName\" -Description \"Morpheus created profile\" -CPUCount ${maxCores} -MemoryMB ${memoryMB} -DynamicMemoryEnabled \$false -MemoryWeight 5000 -VirtualVideoAdapterEnabled \$false -CPUExpectedUtilizationPercent 20 -DiskIops 0 -CPUMaximumPercent 100 -CPUReserve 0 -NumaIsolationRequired \$false -NetworkUtilizationMbps 0 -CPURelativeWeight 100 -HighlyAvailable ${highlyAvailable ? '\$true' : '\$false'} -DRProtectionRequired \$false -CPULimitFunctionality \$false -CPULimitForMigration \$false -CheckpointType Production ${scvmmCapabilityProfile ? '-CapabilityProfile \$CapabilityProfile' : ''} -Generation $generationNumber -JobGroup $hardwareGuid"
            commands << "\$HardwareProfile = Get-SCHardwareProfile -VMMServer localhost | where {\$_.Name -eq \"$hardwareProfileName\"}"
        }

        if (minDynamicMemoryMB && maxDynamicMemoryMB) {
            commands << "\$ignore = Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -DynamicMemoryMinimumMB ${minDynamicMemoryMB}"
            commands << "\$ignore = Set-SCHardwareProfile -HardwareProfile \$HardwareProfile -DynamicMemoryEnabled \$True -DynamicMemoryMaximumMB ${maxDynamicMemoryMB}"
        }

        if (deployingToCloud) {
            commands << "\$cloud = Get-SCCloud -ID \"${zone.regionCode}\""
        }


        if (!cloneVMId) {
            if (isSysprep) {
                commands << "\$OS = Get-SCOperatingSystem -VMMServer localhost | where {\$_.Name -eq \"$OSName\"}"
            }

            def diskJobGuid = UUID.randomUUID().toString()
            //Start with an SCVMM Template or a VHD Image to create the OS Disk and volume
            if (isTemplate && templateId) {
                // For a Template its all good
            } else {
                // virtualImage is an SCVMM VHD - locate this and use to form a Temporary Template
                commands << "\$VirtualHardDisk = Get-SCVirtualHardDisk -VMMServer localhost -ID \"${imageId}\""
                commands << "if (-not \$VirtualHardDisk -or \$VirtualHardDisk.State -eq 'Missing') { Write-Error \"${SOURCE_DISK_MISSING_MESSAGE} (\$(\$VirtualHardDisk.Location))\"; Exit 29 }"
                if (volumePath && !deployingToCloud) {
                    commands << "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost ${generationNumber == '1' ? '-IDE' : '-SCSI'} -Bus 0 -LUN 0 -JobGroup $diskJobGuid -CreateDiffDisk \$false -VirtualHardDisk \$VirtualHardDisk -Path \"$volumePath\" -VolumeType BootAndSystem"
                } else {
                    commands << "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost ${generationNumber == '1' ? '-IDE' : '-SCSI'} -Bus 0 -LUN 0 -JobGroup $diskJobGuid -CreateDiffDisk \$false -VirtualHardDisk \$VirtualHardDisk -VolumeType BootAndSystem"
                }

                dataDisks?.eachWithIndex { dataDisk, index ->
                    def fromDisk
                    if (isSyncdImage) {
                        fromDisk = "\$VirtualHardDisk${index}"
                        def diskExternalId = diskExternalIdMappings[1 + index]?.externalId
                        if(diskExternalId) {
                            commands << "${fromDisk} = Get-SCVirtualHardDisk -VMMServer localhost -ID \"${diskExternalId}\""
                        }
                    }
                    def busNumber = '0'
                    def generateResults = generateDataDiskCommand(busNumber, index, diskJobGuid, (int) dataDisk.maxStorage.div(ComputeUtility.ONE_MEGABYTE), dataDisk.volumePath, fromDisk, deployingToCloud)
                    commands << generateResults.command
                }

                // Create the Temporary Template

                commands << "\$ignore = New-SCVMTemplate -Name \"$templateName\" -Generation $generationNumber -HardwareProfile \$HardwareProfile -JobGroup $diskJobGuid ${isSysprep ? '-OperatingSystem $OS' : '-NoCustomization'}"
                commands << "if( -not \$? ) { Exit 23 }"
                commands << "\$template = Get-SCVMTemplate -All | where { \$_.Name -eq \"$templateName\" }"
            }

            // Use the Template to create a VM Configuration

            commands << "\$virtualMachineConfiguration = New-SCVMConfiguration -VMTemplate \$template -Name \"$vmId\""

            if ((doStatic && doPool) || extraPoolInterfaces) {
                // The VM configuration carries one adapter configuration per NIC in the hardware profile,
                // in creation order. Index into it so each pool IP lands on its own adapter rather than
                // applying the primary's IP/MAC to every adapter at once.
                commands << "\$VNAConfigs = @(Get-SCVirtualNetworkAdapterConfiguration -VMConfiguration \$virtualMachineConfiguration)"
                if (doStatic && doPool) {
                    commands << "\$VNAConfig = \$VNAConfigs[0]"
                    commands << "\$ippool = Get-SCStaticIPAddressPool -ID \"$poolId\""
                    commands << "\$ipaddress = Get-SCIPAddress -IPAddress \"$ipAddress\""
                    commands << "\$ignore = Set-SCVirtualNetworkAdapterConfiguration -VirtualNetworkAdapterConfiguration \$VNAConfig -IPv4Address \$ipaddress -IPv4AddressPool \$ippool -MACAddress \"00:00:00:00:00:00\""
                }
                extraPoolInterfaces.each { extraPool ->
                    def configVar = "\$VNAConfigExtra${extraPool.index}"
                    def poolVar = "\$ippoolExtra${extraPool.index}"
                    def ipVar = "\$ipaddressExtra${extraPool.index}"
                    commands << "${configVar} = \$VNAConfigs[${extraPool.adapterIndex}]"
                    commands << "${poolVar} = Get-SCStaticIPAddressPool -ID \"${extraPool.poolId}\""
                    commands << "${ipVar} = Get-SCIPAddress -IPAddress \"${extraPool.ipAddress}\""
                    commands << "\$ignore = Set-SCVirtualNetworkAdapterConfiguration -VirtualNetworkAdapterConfiguration ${configVar} -IPv4Address ${ipVar} -IPv4AddressPool ${poolVar} -MACAddress \"00:00:00:00:00:00\""
                }
            }

//			commands << "Write-Output \$virtualMachineConfiguration"

            if (isSysprep && unattendPath) {
                // Need to fetch the answerFile
                commands << "\$AnswerFile = Get-SCScript | where {\$_.IsXMLAnswerFile -eq \$True} | where {\$_.SharePath -eq \"$unattendPath\"}"
            }

            // OS Disk configured in Template: Prepare to deploy VM
            if (deployingToCloud) {
                // deployingToCloud - then assign cloud Only - no need to pin Storage paths
                // Deploying to a Cloud $cloud should be available
                commands << "\$ignore = Set-SCVMConfiguration -VMConfiguration \$virtualMachineConfiguration -CapabilityProfile \$CapabilityProfile -cloud \$cloud"
                commands << "\$ignore = Update-SCVMConfiguration -VMConfiguration \$virtualMachineConfiguration"
                commands << "if (-not \$?) { Write-Error \"VM placement failed for cloud ${zone.regionCode}\"; Exit 28 }"
                def newVMString = "\$createdVm = New-SCVirtualMachine -Name \"$vmId\" -VMConfiguration \$virtualMachineConfiguration ${isSysprep ? "-AnswerFile \$AnswerFile" : ""} -HardwareProfile \$HardwareProfile -JobGroup \"$diskJobGuid\" -StartAction \"TurnOnVMIfRunningWhenVSStopped\" -RunAsynchronously -StopAction \"SaveVM\""
                newVMString = appendOSCustomization(newVMString, opts)
                commands << newVMString
            } else {
                //HostGroup deployment NOT TO CLOUD
                if(hostExternalId) {
                    commands << "\$vmHost = Get-SCVMHost -ID \"$hostExternalId\""
                    commands << "\$ignore = Set-SCVMConfiguration -VMConfiguration \$virtualMachineConfiguration -VMHost \$vmHost"
                    commands << "\$ignore = Update-SCVMConfiguration -VMConfiguration \$virtualMachineConfiguration"
                    commands << "if (-not \$?) { Write-Error \"VM placement failed on host ${hostExternalId} (HighlyAvailable=${highlyAvailable}, VolumePath=${volumePath})\"; Exit 28 }"
                    commands << "if (-not \$virtualMachineConfiguration.VMLocation) { Write-Error \"VM placement on host ${hostExternalId} assigned no storage location (VolumePath=${volumePath}). Check the host's placement paths and that the source disk is available in the SCVMM library.\"; Exit 30 }"
                    //Do Not map Additional volumes here - done later
                    def newVMString = "\$createdVm = New-SCVirtualMachine -Name \"$vmId\" -VMConfiguration \$virtualMachineConfiguration ${isSysprep ? "-AnswerFile \$AnswerFile" : ""} ${isTemplate ? "-HardwareProfile \$HardwareProfile" : ""} -JobGroup \"$diskJobGuid\" -StartAction \"TurnOnVMIfRunningWhenVSStopped\" -RunAsynchronously -StopAction \"SaveVM\""
                    newVMString = appendOSCustomization(newVMString, opts)
                    commands << newVMString
                } else {
                    log.error("buildCreateServerCommands : No Host provided")
                }
            }
        } else {
            //Clone request
            def virtualNetworkGuid = UUID.randomUUID().toString()
            // MORPH-20363: the clone copies every source adapter; each one is set to its own request entry (or
            // disconnected when the wizard dropped it) in the clone's job, per the plan built from the source.
            if (!opts.clonePlans?.network) {
                throw new IllegalArgumentException("Clone of ${cloneVMId} has no network adapter plan")
            }
            commands << "\$VM = Get-SCVirtualMachine -VMMServer localhost -ID \"${cloneVMId}\""
            commands.addAll(CloneWizardReconciler.forScvmm().cloneJobCommands(opts.clonePlans as Map, virtualNetworkGuid))
            if (hostExternalId) {
                commands << "\$vmHost = Get-SCVMHost -ID \"$hostExternalId\""
                def newVMString
                if (deployingToCloud) {
                    newVMString = "\$createdVm = New-SCVirtualMachine -VM \$VM -Name \"$vmId\" -JobGroup $virtualNetworkGuid -UseDiffDiskOptimization -RunAsynchronously -Cloud \$cloud -HardwareProfile \$HardwareProfile -StartAction TurnOnVMIfRunningWhenVSStopped -StopAction SaveVM"
                } else {
                    newVMString = "\$createdVm = New-SCVirtualMachine -VM \$VM -Name \"$vmId\" -JobGroup $virtualNetworkGuid -UseDiffDiskOptimization -RunAsynchronously -VMHost \$vmHost -Path \"$volumePath\" -HardwareProfile \$HardwareProfile -StartAction TurnOnVMIfRunningWhenVSStopped -StopAction SaveVM"
                }

                newVMString = appendOSCustomization(newVMString, opts)
                commands << newVMString

            } else {
                def newVMString = "\$createdVm = New-SCVirtualMachine -VM \$VM -Name \"$vmId\" ${deployingToCloud ? "-Cloud \$cloud" : ""} -JobGroup $virtualNetworkGuid -UseDiffDiskOptimization -RunAsynchronously -Cloud \$cloud -HardwareProfile \$HardwareProfile -StartAction TurnOnVMIfRunningWhenVSStopped -StopAction SaveVM"
                newVMString = appendOSCustomization(newVMString, opts)
                commands << newVMString
            }
        }
        commands << "\$createdVm | Select ID, ObjectType"

        rtn.launchCommand = commands.join('\n')
        rtn.hardwareProfileName = hardwareProfileName
        rtn.templateName = templateName
        rtn
    }

    def findBootDiskIndex(diskDrives) {
        def bookDiskIndex = 0
        diskDrives.disks?.eachWithIndex { disk, diskIndex ->
            if (disk.VolumeType == 'BootAndSystem') {
                bookDiskIndex = diskIndex
            }
        }
        bookDiskIndex
    }

    def appendOSCustomization(sourceString, opts) {
        def retString = sourceString
        if (opts.isSysprep && !opts.cloneVMId) {
            if (opts.hostname) {
                retString += " -ComputerName \"${opts.hostname}\""
            }
            if (opts.license?.fullName) {
                retString += " -FullName \"${opts.license.fullName}\""
            }
            if (opts.license?.productKey) {
                retString += " -ProductKey \"${opts.license.productKey}\""
            }
            if (opts.license?.orgName) {
                retString += " -OrganizationName \"${opts.license.orgName}\""
            }
        }

        retString
    }

    def generateDataDiskCommand(busNumber = '0', dataDiskNumber, diskJobGuid, sizeMB, path = null, fromDisk = null, discoverAvailableLUN = false, deployingToCloud = false) {
        def rtn = [command: null, fileName: '']

        // def diskParamMap = [
        //         [type: 'IDE', bus: '0', lun: '1'],
        //         [type: 'IDE', bus: '1', lun: '1']
        // ]

        def diskParams
        // if(dataDiskNumber > 1) {

        // } else {
        // 	diskParams = diskParamMap[dataDiskNumber]
        // }
        diskParams = [type: 'SCSI', bus: busNumber, lun: (dataDiskNumber).toString()]

        def fileName = "data${dataDiskNumber}-${UUID.randomUUID().toString()}.vhd"
        rtn.fileName = fileName

        if (fromDisk && !deployingToCloud) {
            if (path) {
                rtn.command = "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost -${diskParams.type} -Bus ${diskParams.bus} -LUN ${diskParams.lun} -JobGroup ${diskJobGuid} -CreateDiffDisk \$false -VirtualHardDisk $fromDisk -FileName \"$fileName\" -Path \"$path\" -VolumeType None"
                // Can't set size when creating from another existing disk
            } else {
                rtn.command = "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost -${diskParams.type} -Bus ${diskParams.bus} -LUN ${diskParams.lun} -JobGroup ${diskJobGuid} -CreateDiffDisk \$false -VirtualHardDisk $fromDisk -FileName \"$fileName\" -VolumeType None"
                // Can't set size when creating from another existing disk
            }
        } else {
            if (path && !deployingToCloud) {
                rtn.command = "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost -${diskParams.type} -Bus ${diskParams.bus} -LUN ${diskParams.lun} -JobGroup ${diskJobGuid} -VirtualHardDiskSizeMB ${sizeMB} -CreateDiffDisk \$false -Dynamic -FileName \"$fileName\" -Path \"$path\" -VolumeType None"
            } else {
                rtn.command = "\$ignore = New-SCVirtualDiskDrive -VMMServer localhost -${diskParams.type} -Bus ${diskParams.bus} -LUN ${diskParams.lun} -JobGroup ${diskJobGuid} -VirtualHardDiskSizeMB ${sizeMB} -CreateDiffDisk \$false -Dynamic -FileName \"$fileName\" -VolumeType None"
            }

        }

        rtn
    }

    def getScvmmZoneOpts(MorpheusContext context, Cloud cloud) {
        return getScvmmCloudOpts(context, cloud, null)
    }

    def getScvmmCloudOpts(MorpheusContext context, Cloud cloud, controllerServer) {
        def cloudConfig = cloud.getConfigMap()
        def keyPair = context.services.keyPair.find(new DataQuery().withFilter("accountId", cloud?.account?.id))
        return [
                account         : cloud.account,
                zoneConfig      : cloudConfig,
                zone            : cloud,
                zoneId          : cloud?.id,
                publicKey       : keyPair?.publicKey,
                privateKey      : keyPair?.privateKey,
                controllerServer: controllerServer,
                rootSharePath   : cloudConfig['libraryShare'],
                regionCode      : cloud.regionCode
        ]
    }

    def getScvmmControllerOpts(cloud, hypervisor) {
        def serverConfig = hypervisor.getConfigMap()
        def zoneConfig = cloud.getConfigMap()
        log.debug("scvmm hypervisor config:${serverConfig}")
        def configuredDiskPath = zoneConfig.diskPath?.length() > 0 ? zoneConfig.diskPath : serverConfig.diskPath?.length() > 0 ? serverConfig.diskPath : null
        def diskRoot = configuredDiskPath ? configuredDiskPath : defaultRoot + '\\Disks'
        def configuredWorkingPath = zoneConfig.workingPath?.length() > 0 ? zoneConfig.workingPath : serverConfig.workingPath?.length() > 0 ? serverConfig.workingPath : null
        def zoneRoot = configuredWorkingPath ? configuredWorkingPath : defaultRoot
        return [hypervisorConfig: serverConfig, hypervisor: hypervisor, sshHost: hypervisor.sshHost, sshUsername: hypervisor.sshUsername,
                sshPassword     : hypervisor.sshPassword, zoneRoot: zoneRoot, diskRoot: diskRoot]
    }

    def getScvmmZoneAndHypervisorOpts(morpheusContext, cloud, hypervisor) {
        getScvmmCloudOpts(morpheusContext, cloud, hypervisor) + getScvmmControllerOpts(cloud, hypervisor)
    }

    def wrapExecuteCommand(String command, Map opts = [:]) {
        // log the target, not the whole opts map: it carries sshPassword and cloud config
        log.debug "Executing command on ${opts?.sshHost ?: 'unknown host'} (cloud ${opts?.zoneId ?: opts?.zone?.id ?: '?'}): ${command}"
        def out = executeCommand(command, opts)

        if (out != null && !commandSucceeded(out)) {
            log.warn("Command on ${opts?.sshHost ?: 'unknown host'} failed: success=${out.success} exitCode=${out.exitCode} " +
                    "error=${cleanPowerShellError(out.error)?.take(4000) ?: 'none'} output=${out.output?.toString()?.take(2000)}")
        }

        if (out.data) {
            def payload = out.data.toString().trim()
            if (payload) {
                if (!payload.startsWith('[')) {
                    payload = "[${payload}]"
                }

                log.debug "Received: ${JsonOutput.prettyPrint(payload)}"

                out.data = new groovy.json.JsonSlurper().parseText(payload)
            } else {
                out.data = ''
            }
        }
        out
    }

    def loadControllerServer(opts) {
        if (opts?.controllerServerId) {
            opts.controllerServer = morpheusContext?.services?.computeServer?.get(opts.controllerServerId)
        }
    }

    def isHostInHostGroup(String currentHostPath, String testHostPath) {
        return (currentHostPath == testHostPath || (testHostPath && currentHostPath?.startsWith(testHostPath + "\\")))
    }

    def extractFileName(imageName) {
        def rtn = imageName
        def lastIndex = imageName?.lastIndexOf('/')
        if (lastIndex > -1)
            rtn = imageName.substring(lastIndex + 1)
        return rtn
    }

    def extractImageFileName(imageName) {
        def rtn = extractFileName(imageName)
        if (rtn.indexOf('.tar.gz') > -1)
            rtn = rtn.replaceAll('.tar.gz', '')
        if (rtn.indexOf('.gz') > -1)
            rtn = rtn.replaceAll('.gz', '')
        return rtn
    }

    def formatImageFolder(imageName) {
        def rtn = imageName
        rtn = rtn.replaceAll(' ', '_')
        rtn = rtn.replaceAll('\\.', '_')
    }

    def getScvmmInitializationOpts(cloud) {
        def cloudConfig = cloud.getConfigMap()
        def diskRoot = cloudConfig.diskPath?.length() > 0 ? cloudConfig.diskPath : defaultRoot + '\\Disks'
        def cloudRoot = cloudConfig.workingPath?.length() > 0 ? cloudConfig.workingPath : defaultRoot
        return [sshHost : cloudConfig.host, sshUsername: getUsername(cloud), sshPassword: getPassword(cloud), zoneRoot: cloudRoot,
                diskRoot: diskRoot]
    }

    private getUsername(Cloud cloud) {
		((cloud.accountCredentialLoaded && cloud.accountCredentialData) ? cloud.accountCredentialData?.username : cloud.getConfigProperty('username')) ?: 'dunno'
    }

    private getPassword(Cloud cloud) {
		(cloud.accountCredentialLoaded && cloud.accountCredentialData) ? cloud.accountCredentialData?.password : cloud.getConfigProperty('password')
    }
}
