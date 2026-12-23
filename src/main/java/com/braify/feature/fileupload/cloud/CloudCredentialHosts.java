package com.braify.feature.fileupload.cloud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tenant-supplied cloud credentials can name the server the SDK talks to (an Azure connection
 * string's {@code BlobEndpoint}, a Google key's {@code token_uri}). Left unchecked, an Org Admin
 * could point Braify's server at an internal address. These checks run before a client is built,
 * so they cover saving, testing and every later use of the credentials.
 */
final class CloudCredentialHosts {

    private CloudCredentialHosts() {}

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Azure Storage endpoint suffixes (public cloud and the sovereign clouds). */
    private static final List<String> AZURE_SUFFIXES = List.of(
            "core.windows.net", "core.chinacloudapi.cn", "core.usgovcloudapi.net", "core.cloudapi.de");

    private static final Set<String> GOOGLE_TOKEN_URIS = Set.of(
            "https://oauth2.googleapis.com/token", "https://accounts.google.com/o/oauth2/token");

    /** Throws {@link IllegalArgumentException} unless every endpoint in the connection string is Azure Storage over https. */
    static void assertAzureConnectionString(String connectionString) {
        if (connectionString == null || connectionString.isBlank())
            throw new IllegalArgumentException("The Azure connection string is empty.");
        for (String part : connectionString.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String key   = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String value = part.substring(eq + 1).trim();
            if (key.equals("usedevelopmentstorage") || key.equals("developmentstorageproxyuri"))
                throw new IllegalArgumentException("Development-storage connection strings aren't supported.");
            if (key.equals("defaultendpointsprotocol") && !value.equalsIgnoreCase("https"))
                throw new IllegalArgumentException("The Azure connection string must use https.");
            if (key.equals("endpointsuffix") && !AZURE_SUFFIXES.contains(value.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("The Azure connection string's EndpointSuffix isn't an Azure Storage domain.");
            if (key.endsWith("endpoint") && !isAzureStorageUrl(value))
                throw new IllegalArgumentException("The Azure connection string points at a server that isn't Azure Storage.");
        }
    }

    private static boolean isAzureStorageUrl(String url) {
        try {
            URI u = URI.create(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            return AZURE_SUFFIXES.stream().anyMatch(s -> host.endsWith("." + s));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Throws {@link IllegalArgumentException} unless the key is a plain Google service-account key
     * that gets its tokens from Google. Other credential types ({@code external_account}, …) can
     * make the SDK call an arbitrary URL or read a local file.
     */
    static void assertGoogleServiceAccount(String serviceAccountJson) {
        JsonNode root;
        try {
            root = JSON.readTree(serviceAccountJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("The Google service-account key isn't valid JSON.");
        }
        if (root == null || !root.isObject())
            throw new IllegalArgumentException("The Google service-account key isn't valid JSON.");
        if (!"service_account".equals(root.path("type").asText("")))
            throw new IllegalArgumentException("Use a Google service-account key (type \"service_account\").");
        String tokenUri = root.path("token_uri").asText("");
        if (!tokenUri.isEmpty() && !GOOGLE_TOKEN_URIS.contains(tokenUri))
            throw new IllegalArgumentException("The Google key's token_uri isn't a Google address.");
        String universe = root.path("universe_domain").asText("");
        if (!universe.isEmpty() && !universe.equals("googleapis.com"))
            throw new IllegalArgumentException("The Google key's universe_domain isn't googleapis.com.");
    }
}
