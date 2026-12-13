package com.btctech.mailapp.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UsernamePolicyTest {

    @Test
    void generateBusinessHandleFromPanName_stripsSuffixes() {
        assertEquals("betasoftnet", UserService.generateBusinessHandleFromPanName("Beta Softnet Pvt Ltd"));
        assertEquals("betasoftnet", UserService.generateBusinessHandleFromPanName("Beta Softnet Private Limited"));
        assertEquals("acmetech", UserService.generateBusinessHandleFromPanName("Acme Tech Ltd."));
    }

    @Test
    void isBlockedGenericShortHandle_blocksShortOrGeneric() {
        assertTrue(UserService.isBlockedGenericShortHandle("beta"));
        assertTrue(UserService.isBlockedGenericShortHandle("admin"));
        assertTrue(UserService.isBlockedGenericShortHandle("abc12"));
        assertFalse(UserService.isBlockedGenericShortHandle("betasoftnet"));
    }
}
