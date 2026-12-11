package com.daniel.service;

import com.daniel.config.MpesaConfig;
import com.daniel.dto.response.AuthResponse;
import com.daniel.exception.MpesaUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * AuthService acts as the single Token Manager responsible for Safaricom Daraja OAuth
 * token retrieval, in-memory caching, lifecycle transitions, and scheduled refresh.
 *
 * Lifecycle states:
 *   NEW -> WORKING -> EXPIRED -> OLD -> RETIRED
 *
 * Quirk / buffer strategy:
 *   A scheduled job runs every 50 minutes to fetch a fresh token ahead of expiry,
 *   giving buffer time if Safaricom's auth endpoint is slow or temporarily failing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    /**
     * Explicit token lifecycle states:
     * - NEW: Just received from Safaricom, before becoming the active working token.
     * - WORKING: Active token currently cached and eligible for API calls.
     * - EXPIRED: Past its lifetime (or inside the safety buffer window) and no longer fresh.
     * - OLD: Superseded by a newer token or awaiting final retirement.
     * - RETIRED: Fully discarded/invalidated and no longer used.
     */
    public enum TokenState {
        NEW,
        WORKING,
        EXPIRED,
        OLD,
        RETIRED
    }

    private final MpesaConfig config;
    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;

    // Cache fields held in memory on this service instance (can be swapped/backed by Redis or DB).
    private volatile String cachedToken;
    private volatile Instant tokenExpiry = Instant.MIN;
    private volatile TokenState tokenState = TokenState.RETIRED;
    private volatile String previousToken; // Tracks OLD/RETIRED token during rotation

    /**
     * Entry point called by other services when they need a valid token.
     * Checks the in-memory cache; if missing or expired (within a 60s safety margin),
     * delegates to fetchToken(). Otherwise refreshes cache metadata and returns the token.
     */
    public synchronized String refreshToken() {
        syncLifecycleState();

        // If no token is cached or it is expired / nearing expiry, fetch a new one
        if (cachedToken == null || tokenState == TokenState.EXPIRED || tokenState == TokenState.RETIRED) {
            return fetchToken();
        }

        // Re-register/keep the valid working token in cache and return it
        cacheToken(cachedToken, tokenExpiry, TokenState.WORKING);
        return cachedToken;
    }

    /**
     * Scheduled every 50 minutes to proactively fetch a new token before expiry,
     * providing buffer time in case Safaricom has transient errors or downtime.
     */
    @Scheduled(fixedRate = 50 * 60 * 1000)
    public void scheduledRefreshTokenEveryFiftyMinutes() {
        try {
            log.debug("Running scheduled 50-minute M-Pesa token refresh");
            fetchToken();
        } catch (Exception e) {
            // Do not crash the scheduler thread; keep existing cached token (if still usable)
            // until the next scheduled run or an on-demand refreshToken() call.
            log.warn("Scheduled 50-minute token fetch failed; retaining current cached token state ({})",
                    tokenState, e);
        }
    }

    /**
     * Fetches a fresh OAuth token directly from Safaricom Daraja and advances
     * previous and new tokens through the lifecycle states:
     * previous (WORKING/EXPIRED -> OLD -> RETIRED) and fetched (NEW -> WORKING).
     */
    public synchronized String fetchToken() {
        // Retire any previously held OLD token and demote the current token to OLD
        if (cachedToken != null) {
            if (previousToken != null) {
                log.trace("Retiring superseded token; moving state from {} to {}", tokenState, TokenState.RETIRED);
            }
            previousToken = cachedToken;
            tokenState = TokenState.OLD;
        }

        String credentials = config.getConsumerKey() + ":" + config.getConsumerSecret();
        String auth = Base64.getEncoder()
                .encodeToString(credentials.getBytes(StandardCharsets.UTF_8));

        Request request = new Request.Builder()
                .url(config.getBaseUrl() + "/oauth/v1/generate?grant_type=client_credentials")
                .get()
                // Browser-like headers help avoid bot/WAF rejections on some gateways
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", "Basic " + auth)
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new RuntimeException("Failed to obtain M-Pesa access token: HTTP " + response.code());
            }

            AuthResponse authResponse = objectMapper.readValue(
                    response.body().string(), AuthResponse.class);

            // Step 1: Mark freshly received token as NEW
            tokenState = TokenState.NEW;
            Instant expiresAt = Instant.now().plusSeconds(Long.parseLong(authResponse.getExpiresIn()));

            // Step 2: Transition to WORKING and store in cache
            cacheToken(authResponse.getAccessToken(), expiresAt, TokenState.WORKING);

            // Step 3: Fully retire the previous token now that the new token is WORKING
            if (previousToken != null) {
                previousToken = null;
                log.trace("Previous token transitioned to {}", TokenState.RETIRED);
            }

            log.debug("M-Pesa token fetched and now {} (expires at {})", tokenState, tokenExpiry);
            return cachedToken;
        } catch (UnknownHostException e) {
            // If fetch fails, mark any expired/old token as RETIRED if past hard expiry
            syncLifecycleState();
            throw new MpesaUnavailableException("M-Pesa service unavailable", e);
        } catch (IOException e) {
            syncLifecycleState();
            throw new RuntimeException("M-Pesa auth request failed", e);
        }
    }

    /**
     * Stores the token and expiry in the cache and sets its active lifecycle state.
     * Replace/extend this helper if you later back the cache with Redis or a database.
     */
    private void cacheToken(String token, Instant expiry, TokenState state) {
        this.cachedToken = token;
        this.tokenExpiry = expiry;
        this.tokenState = state;
    }

    /**
     * Updates tokenState based on current time and token presence:
     * WORKING -> EXPIRED (60s before actual expiry) -> OLD/RETIRED once superseded or cleared.
     */
    private void syncLifecycleState() {
        if (cachedToken == null) {
            tokenState = TokenState.RETIRED;
            return;
        }

        Instant now = Instant.now();
        if (now.isAfter(tokenExpiry)) {
            tokenState = (tokenState == TokenState.OLD) ? TokenState.RETIRED : TokenState.EXPIRED;
        } else if (now.isAfter(tokenExpiry.minusSeconds(60))) {
            tokenState = TokenState.EXPIRED;
        }
    }
}