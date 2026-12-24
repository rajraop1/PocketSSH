package com.pocketssh.app.accounts;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class UserAccountTest {
    @Test
    public void keyOnlyAccountIsUsableWithoutPassword() {
        UserAccount account = new UserAccount("jumbojet", true, false, 1L, 1);

        assertFalse(account.passwordEnabled());
        assertTrue(account.hasAuthenticationMethod());
    }

    @Test
    public void accountWithoutPasswordOrKeyIsNotUsable() {
        UserAccount account = new UserAccount("jumbojet", true, false, 1L, 0);

        assertFalse(account.hasAuthenticationMethod());
    }

    @Test
    public void existingPasswordAccountRemainsUsableWithoutKeys() {
        UserAccount account = new UserAccount("existing", true, true, 1L, 0);

        assertTrue(account.passwordEnabled());
        assertTrue(account.hasAuthenticationMethod());
    }
}
