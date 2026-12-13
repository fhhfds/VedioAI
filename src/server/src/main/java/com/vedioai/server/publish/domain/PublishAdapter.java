package com.vedioai.server.publish.domain;

public interface PublishAdapter {

    PublishResult publish(PublishPayload payload);

    /**
     * Checks a previously UNKNOWN row without publishing it again.
     */
    PublishResult reconcile(PublishPayload payload);
}