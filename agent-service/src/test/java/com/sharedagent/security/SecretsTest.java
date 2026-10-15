package com.sharedagent.security;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.Base64;

class SecretsTest {
    private final String key = Base64.getEncoder().encodeToString(new byte[32]);
    @Test void encryptsWithUniqueNonceAndRejectsTampering() {
        Secrets secrets = new Secrets(key);
        String first = secrets.encrypt("credential-one"), second = secrets.encrypt("credential-one");
        assertNotEquals(first, second);
        assertFalse(first.contains("credential-one"));
        assertEquals("credential-one", secrets.decrypt(first));
        assertThrows(RuntimeException.class, () -> secrets.decrypt(first.substring(1)));
    }
    @Test void rejectsWrongKeyAndMalformedKey() {
        assertThrows(IllegalArgumentException.class, () -> new Secrets("bad"));
        byte[] other = new byte[32]; other[0]=1;
        assertThrows(RuntimeException.class, () -> new Secrets(Base64.getEncoder().encodeToString(other)).decrypt(new Secrets(key).encrypt("secret")));
    }
    @Test void hashesCredentialsWithoutStoringTheirValue() {
        Secrets secrets = new Secrets(key);
        assertNotEquals("token", secrets.hash("token"));
        assertEquals(secrets.hash("token"), secrets.hash("token"));
        assertNotEquals(secrets.hash("token"), secrets.hash("other"));
    }
}
