// (c) Copyright 2026 Hewlett Packard Enterprise Development LP

package com.morpheusdata.scvmm

import com.morpheusdata.core.MorpheusAsyncServices
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.MorpheusStorageVolumeService
import com.morpheusdata.model.Account
import com.morpheusdata.model.Cloud
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.StorageVolume
import com.morpheusdata.request.ResizeRequest
import com.morpheusdata.scvmm.logging.PrefixedLoggerFactory
import io.reactivex.rxjava3.core.Single
import spock.lang.Specification

/**
 * Reconfigure started from the server (Compute) page posts the legacy form, where unset numeric volume fields
 * arrive as "" instead of null. Adding a volume that way must work like it does from the Instance page.
 */
class ScvmmProvisionProviderResizeVolumeSpec extends Specification {

    private static final long GB = 1024L * 1024L * 1024L

    MorpheusContext context = Mock()
    MorpheusAsyncServices async = Mock()
    MorpheusStorageVolumeService storageVolumes = Mock()
    ScvmmApiService apiService = Mock()
    ScvmmProvisionProvider provider

    def setup() {
        context.getAsync() >> async
        async.getStorageVolume() >> storageVolumes
        provider = GroovySpy(ScvmmProvisionProvider, constructorArgs: [null, context])
        // production closures resolve the context/log fields dynamically; on a GroovySpy that becomes getContext()/getLog()
        provider.getContext() >> context
        provider.getLog() >> PrefixedLoggerFactory.getLogger(ScvmmProvisionProvider)
        provider.apiService = apiService
    }

    private static ComputeServer server() {
        def server = new ComputeServer(id: 17L, externalId: 'vm-17', maxMemory: GB, maxCores: 1L,
                cloud: new Cloud(id: 1L), account: new Account(id: 1L),
                volumes: [new StorageVolume(id: 5L, name: 'root', rootVolume: true, maxStorage: 10 * GB)])
        server.setConfigProperty('generation', 'generation2')
        return server
    }

    private static Map formVolume(Map overrides = [:]) {
        [name: 'data-1', size: '5', rootVolume: false, storageType: '1', datastoreId: '3', id: '-1',
         maxIOPS: '', maxStorage: 5 * GB] + overrides
    }

    private void stubServer(ComputeServer srv) {
        provider.getMorpheusServer(17L) >> srv
        provider.saveAndGet(_ as ComputeServer) >> { ComputeServer s -> s }
        provider.getAllScvmmServerOpts(_) >> [:]
        provider.getVolumePathForDatastore(_) >> null
        provider.loadDatastoreForVolume(*_) >> null
    }

    def "a volume added from the server Reconfigure form with blank IOPS is created"() {
        given:
        def srv = server()
        stubServer(srv)
        def volumeAdd = formVolume(maxIOPS: maxIOPS)
        StorageVolume created = null

        when:
        def result = provider.resizeServer(srv, new ResizeRequest(maxMemory: GB, maxCores: 1L, volumesAdd: [volumeAdd]), [volumes: [volumeAdd]])

        then:
        1 * apiService.createAndAttachDisk(_, _, true) >> [success: true, disk: [VhdLocation: 'C:\\vm\\data.vhdx', VhdID: 'vhd-1']]
        1 * storageVolumes.create(_, srv) >> { List<StorageVolume> vols, ComputeServer s -> created = vols[0]; Single.just(true) }
        result.success
        created.maxIOPS == expectedIops
        created.maxStorage == 5 * GB
        created.externalId == 'vhd-1'

        where:
        maxIOPS || expectedIops
        ''      || null
        null    || null
        '500'   || 500
    }

    def "a volume that can't be built fails before any disk is created in SCVMM"() {
        given:
        def srv = server()
        stubServer(srv)
        def volumeAdd = formVolume(maxIOPS: 'abc')

        when:
        def result = provider.resizeServer(srv, new ResizeRequest(maxMemory: GB, maxCores: 1L, volumesAdd: [volumeAdd]), [volumes: [volumeAdd]])

        then:
        0 * apiService.createAndAttachDisk(*_)
        !result.success
    }
}
