package dev.tapri.dispatch;

import dev.tapri.dispatch.orders.StateMachine;
import org.junit.jupiter.api.Test;

import static dev.tapri.dispatch.orders.StateMachine.Check.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StateMachineTest {
    @Test
    void happyPathNeedsTheRightRoles() {
        assertEquals(OK, StateMachine.check("PLACED", "ACCEPTED", "restaurant"));
        assertEquals(OK, StateMachine.check("ACCEPTED", "READY", "restaurant"));
        assertEquals(OK, StateMachine.check("READY", "PICKED_UP", "rider"));
        assertEquals(OK, StateMachine.check("PICKED_UP", "DELIVERED", "rider"));
    }

    @Test
    void skippingAndGoingBackwardsIsIllegal() {
        assertEquals(ILLEGAL, StateMachine.check("PLACED", "READY", "admin"));
        assertEquals(ILLEGAL, StateMachine.check("READY", "ACCEPTED", "admin"));
        assertEquals(ILLEGAL, StateMachine.check("DELIVERED", "PICKED_UP", "admin"));
    }

    @Test
    void cancellationRules() {
        assertEquals(OK, StateMachine.check("PLACED", "CANCELLED", "customer"));
        assertEquals(OK, StateMachine.check("ACCEPTED", "CANCELLED", "restaurant"));
        assertEquals(FORBIDDEN, StateMachine.check("READY", "CANCELLED", "customer"));
        assertEquals(OK, StateMachine.check("READY", "CANCELLED", "admin"));
        assertEquals(ILLEGAL, StateMachine.check("PICKED_UP", "CANCELLED", "admin"));
        assertEquals(ILLEGAL, StateMachine.check("DELIVERED", "CANCELLED", "admin"));
    }

    @Test
    void wrongRoleIsStopped() {
        assertEquals(FORBIDDEN, StateMachine.check("PLACED", "ACCEPTED", "customer"));
        assertEquals(FORBIDDEN, StateMachine.check("READY", "PICKED_UP", "restaurant"));
    }
}
