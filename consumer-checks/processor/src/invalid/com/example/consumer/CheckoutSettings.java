package com.example.consumer;

import com.mymarz.annotation.Marz;

/** Compiles only without the processor. */
class CheckoutSettings {
    @Marz(key = "checkout.enabled")
    private boolean checkoutEnabled;

    @Marz(key = "checkout.limit")
    static volatile int limit;

    @Marz(key = "checkout.region")
    final String region = "eu";
}
