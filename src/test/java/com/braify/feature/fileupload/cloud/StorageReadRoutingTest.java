package com.braify.feature.fileupload.cloud;

import com.braify.feature.cloudconfig.model.OrgCloudConfig;
import com.braify.feature.organization.model.Organization;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StorageReadRoutingTest {

    private static OrgCloudConfig cfg(OrgCloudConfig.CloudProvider p, String bucket) {
        return OrgCloudConfig.builder().cloud(p).bucket(bucket).build();
    }

    @Test
    void filesInAPreviousBucketUseThatBucketsConfig() {
        Organization org = new Organization();
        org.setCloudConfig(cfg(OrgCloudConfig.CloudProvider.AWS, "new-bucket"));
        OrgCloudConfig old = cfg(OrgCloudConfig.CloudProvider.AWS, "old-bucket");
        OrgCloudConfig older = cfg(OrgCloudConfig.CloudProvider.GCP, "gcp-bucket");
        org.setPreviousCloudConfigs(List.of(older, old));

        assertThat(StorageConfigResolver.previousFor(org, "old-bucket")).isSameAs(old);
        assertThat(StorageConfigResolver.previousFor(org, "gcp-bucket")).isSameAs(older);
        assertThat(StorageConfigResolver.previousFor(org, "new-bucket")).isNull();   // current, not archived
        assertThat(StorageConfigResolver.previousFor(org, null)).isNull();
    }

    @Test
    void theMostRecentArchivedConfigWins() {
        Organization org = new Organization();
        OrgCloudConfig first = cfg(OrgCloudConfig.CloudProvider.AWS, "b");
        OrgCloudConfig later = cfg(OrgCloudConfig.CloudProvider.AWS, "b");
        org.setPreviousCloudConfigs(List.of(first, later));
        assertThat(StorageConfigResolver.previousFor(org, "b")).isSameAs(later);
    }
}
