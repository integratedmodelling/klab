package org.integratedmodelling.klab.stac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Set;

import org.hortonmachine.gears.io.stac.auth.HMStacAccess;
import org.integratedmodelling.klab.api.auth.IIdentity;
import org.integratedmodelling.klab.api.auth.IUserIdentity;
import org.integratedmodelling.klab.api.runtime.monitoring.IMonitor;
import org.integratedmodelling.klab.rest.CustomPropertyRest;
import org.integratedmodelling.klab.rest.Group;
import org.junit.jupiter.api.Test;

import klab.commons.customProperties.CustomPropertyKey;
import klab.commons.customProperties.auth.BearerAuth;

class STACAccessTest {

    private static final String CATALOG = "https://catalog.example/stac";
    private static final String COLLECTION = CATALOG + "/collections/test";

    @Test
    void resourceAndMonitorAccessUseTheSuppliedUsersGroups() {
        IUserIdentity alice = userWithToken("alice-token");
        IUserIdentity bob = userWithToken("bob-token");

        IMonitor monitor = mock(IMonitor.class);
        IIdentity task = mock(IIdentity.class);
        when(monitor.getIdentity()).thenReturn(task);
        when(task.getParentIdentity()).thenReturn(bob);

        assertEquals("Bearer alice-token", authorization(STACAccess.forResource(null, alice)));
        assertEquals("Bearer bob-token", authorization(STACAccess.forMonitor(monitor)));
        assertFalse(STACAccess.forResource(null, null).isAuthenticated(COLLECTION));
        assertFalse(STACAccess.forMonitor(null).isAuthenticated(COLLECTION));
    }

    private static String authorization(HMStacAccess access) {
        return access.getAuthentication(COLLECTION).getHeaders(COLLECTION).get("Authorization");
    }

    private static IUserIdentity userWithToken(String token) {
        CustomPropertyRest property = mock(CustomPropertyRest.class);
        when(property.getValueObject()).thenReturn(Map.of(CATALOG, new BearerAuth(token)));
        Group group = mock(Group.class);
        when(group.getCustomPropertyMap()).thenReturn(Map.of(CustomPropertyKey.URL_AUTH_KEYS.getKey(), property));

        IUserIdentity user = mock(IUserIdentity.class);
        when(user.getGroups()).thenReturn(Set.of(group));
        return user;
    }
}
