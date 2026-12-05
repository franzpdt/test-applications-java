package com.example.projectapi;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The WIF route must not exist, and the other routes must not change, when WIF is not configured. */
class LambdaHandlerWifTest {

    private static APIGatewayV2HTTPResponse get(String path) {
        APIGatewayV2HTTPEvent event = APIGatewayV2HTTPEvent.builder()
                .withRawPath(path)
                .withRequestContext(APIGatewayV2HTTPEvent.RequestContext.builder()
                        .withHttp(APIGatewayV2HTTPEvent.RequestContext.Http.builder().withMethod("GET").build())
                        .build())
                .build();
        Context context = mock(Context.class);
        when(context.getAwsRequestId()).thenReturn("test-request");
        return new LambdaHandler().handleRequest(event, context);
    }

    @Test
    void wifRouteIsNotFoundWithoutConfiguration() {
        // the test environment has no WIF_TARGET_URL / WIF_AUDIENCES
        assertThat(System.getenv("WIF_TARGET_URL")).isNull();

        APIGatewayV2HTTPResponse response = get("/api/wif/call");

        assertThat(response.getStatusCode()).isEqualTo(404);
        assertThat(response.getBody()).isEqualTo("Not Found");
    }

    @Test
    void existingRoutesAreUnchanged() {
        APIGatewayV2HTTPResponse response = get("/api/projects");

        assertThat(response.getStatusCode()).isEqualTo(200);
        assertThat(response.getBody()).contains("Phoenix").contains("Nightwatch");
    }
}
