package org.integratedmodelling.klab.stac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.integratedmodelling.klab.api.auth.IUserIdentity;
import org.integratedmodelling.klab.api.runtime.IContextualizationScope;
import org.integratedmodelling.klab.api.runtime.ISession;
import org.integratedmodelling.klab.exceptions.KlabIllegalStateException;
import org.junit.jupiter.api.Test;

class STACEncoderTest {

    @Test
    void inferenceUsernameFollowsTheCurrentSession() {
        IContextualizationScope aliceScope = scopeForUser("alice");
        IContextualizationScope bobScope = scopeForUser("bob");

        assertEquals("alice", STACEncoder.getInferenceUsername(aliceScope));
        assertEquals("bob", STACEncoder.getInferenceUsername(bobScope));
        assertEquals("alice", STACEncoder.getInferenceUsername(aliceScope));
    }

    @Test
    void inferenceWithoutASessionFailsExplicitly() {
        IContextualizationScope scope = mock(IContextualizationScope.class);

        assertThrows(KlabIllegalStateException.class, () -> STACEncoder.getInferenceUsername(scope));
    }

    private static IContextualizationScope scopeForUser(String username) {
        IUserIdentity user = mock(IUserIdentity.class);
        when(user.getUsername()).thenReturn(username);

        ISession session = mock(ISession.class);
        when(session.getUser()).thenReturn(user);

        IContextualizationScope scope = mock(IContextualizationScope.class);
        when(scope.getSession()).thenReturn(session);
        return scope;
    }
}
