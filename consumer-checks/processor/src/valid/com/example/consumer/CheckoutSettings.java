package com.example.consumer;

import com.mymarz.annotation.Marz;

class CheckoutSettings {
    @Marz(key = "checkout.enabled")
    private volatile boolean checkoutEnabled;

    @Marz(key = "checkout.limit")
    volatile int limit;
}
