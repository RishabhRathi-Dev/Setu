package io.setu.client;

import io.setu.core.protocol.BrokerResponse;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** One admitted async request, which can span multiple serialized exchanges. */
@FunctionalInterface
interface ClientTask {
    BrokerResponse run(BooleanSupplier cancelled) throws IOException;
}
