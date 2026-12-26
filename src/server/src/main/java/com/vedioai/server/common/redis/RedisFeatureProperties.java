package com.vedioai.server.common.redis;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "vedioai.redis")
public class RedisFeatureProperties {

    private boolean enabled = false;
    private boolean rateLimitEnabled = true;
    private boolean sessionCacheEnabled = true;
    private boolean hotCacheEnabled = true;
    private boolean rateLimitFailClosed = true;
    private Duration cacheLogicalTtl = Duration.ofMinutes(5);
    private Duration cacheNullTtl = Duration.ofSeconds(60);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRateLimitEnabled() {
        return enabled && rateLimitEnabled;
    }

    public void setRateLimitEnabled(boolean rateLimitEnabled) {
        this.rateLimitEnabled = rateLimitEnabled;
    }

    public boolean isSessionCacheEnabled() {
        return enabled && sessionCacheEnabled;
    }

    public void setSessionCacheEnabled(boolean sessionCacheEnabled) {
        this.sessionCacheEnabled = sessionCacheEnabled;
    }

    public boolean isHotCacheEnabled() {
        return enabled && hotCacheEnabled;
    }

    public void setHotCacheEnabled(boolean hotCacheEnabled) {
        this.hotCacheEnabled = hotCacheEnabled;
    }

    public boolean isRateLimitFailClosed() {
        return rateLimitFailClosed;
    }

    public void setRateLimitFailClosed(boolean rateLimitFailClosed) {
        this.rateLimitFailClosed = rateLimitFailClosed;
    }

    public Duration getCacheLogicalTtl() {
        return cacheLogicalTtl;
    }

    public void setCacheLogicalTtl(Duration cacheLogicalTtl) {
        this.cacheLogicalTtl = cacheLogicalTtl;
    }

    public Duration getCacheNullTtl() {
        return cacheNullTtl;
    }

    public void setCacheNullTtl(Duration cacheNullTtl) {
        this.cacheNullTtl = cacheNullTtl;
    }

}