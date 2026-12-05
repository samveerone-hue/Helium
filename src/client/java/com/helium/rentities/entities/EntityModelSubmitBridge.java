package com.helium.rentities.entities;

/**
 * Narrow mixin boundary for the Rentities solid-model batch.
 * All policy, resource creation, capture and fallback handling lives in
 * RentitiesEntityBatcher so the mixin remains independent of render internals.
 */
public final class EntityModelSubmitBridge {
    private EntityModelSubmitBridge() {
    }

    public static void beginSolidPass() {
        RentitiesEntityBatcher.beginSolidPass();
    }

    public static boolean tryRender(Object submit, Object renderType, Object fallbackBuffer) {
        return RentitiesEntityBatcher.tryQueue(submit, renderType, fallbackBuffer);
    }

    public static void endSolidPass() {
        RentitiesEntityBatcher.endSolidPass();
    }
}
