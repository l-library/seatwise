package com.seatwise.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class AppealControllerTest {

    private final AppealService service = mock(AppealService.class);
    private final AppealController controller = new AppealController(service);

    @Test
    void administratorCanReadEvidenceForAdjudication() {
        controller.get("ap_7", request(Auth.Role.ADMIN));
        verify(service).getForAdmin(7L);
    }

    @Test
    void studentReadStillEnforcesOwnershipInTheService() {
        controller.get("ap_7", request(Auth.Role.STUDENT));
        verify(service).getForUser("reader-1", 7L);
    }

    @Test
    void operatorCannotReadAppeals() {
        ProblemException error = assertThrows(ProblemException.class,
                () -> controller.get("ap_7", request(Auth.Role.OPERATOR)));
        assertEquals(HttpStatus.FORBIDDEN, error.status());
        verifyNoInteractions(service);
    }

    @Test
    void anonymousCannotReadAppeals() {
        ProblemException error = assertThrows(ProblemException.class,
                () -> controller.get("ap_7", new MockHttpServletRequest()));
        assertEquals(HttpStatus.UNAUTHORIZED, error.status());
        verifyNoInteractions(service);
    }

    private MockHttpServletRequest request(Auth.Role role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(Auth.CURRENT_USER_ATTRIBUTE, new Auth.CurrentUser("reader-1", role));
        return request;
    }
}
