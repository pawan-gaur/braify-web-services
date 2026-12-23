package com.braify.feature.fileupload.cloud;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudCredentialHostsTest {

    @Test
    void azureAcceptsNormalConnectionStrings() {
        assertDoesNotThrow(() -> CloudCredentialHosts.assertAzureConnectionString(
                "DefaultEndpointsProtocol=https;AccountName=acct;AccountKey=abc==;EndpointSuffix=core.windows.net"));
        assertDoesNotThrow(() -> CloudCredentialHosts.assertAzureConnectionString(
                "BlobEndpoint=https://acct.blob.core.windows.net/;SharedAccessSignature=sv=2022&sig=x"));
    }

    @Test
    void azureRejectsOtherServers() {
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertAzureConnectionString(
                "BlobEndpoint=http://169.254.169.254/;AccountName=a;AccountKey=b"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertAzureConnectionString(
                "BlobEndpoint=https://evil.example.com/;AccountName=a;AccountKey=b"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertAzureConnectionString(
                "DefaultEndpointsProtocol=https;AccountName=a;AccountKey=b;EndpointSuffix=internal.local"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertAzureConnectionString(
                "UseDevelopmentStorage=true"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertAzureConnectionString(
                "blobendpoint=https://core.windows.net.evil.com/;AccountName=a;AccountKey=b"));
    }

    @Test
    void googleAcceptsOnlyPlainServiceAccountKeys() {
        assertDoesNotThrow(() -> CloudCredentialHosts.assertGoogleServiceAccount(
                "{\"type\":\"service_account\",\"token_uri\":\"https://oauth2.googleapis.com/token\"}"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertGoogleServiceAccount(
                "{\"type\":\"service_account\",\"token_uri\":\"http://169.254.169.254/token\"}"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertGoogleServiceAccount(
                "{\"type\":\"external_account\",\"credential_source\":{\"url\":\"http://10.0.0.1/\"}}"));
        assertThrows(IllegalArgumentException.class, () -> CloudCredentialHosts.assertGoogleServiceAccount("not json"));
    }
}
