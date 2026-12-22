package nl.koppeltaal.hapi.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import ca.uhn.fhir.jpa.starter.Application;
import ca.uhn.fhir.jpa.subscription.channel.subscription.SubscriptionDeliveryListenerFactory;
import ca.uhn.fhir.jpa.subscription.match.matcher.subscriber.SubscriptionMatchingListener;
import ca.uhn.fhir.jpa.subscription.model.CanonicalSubscriptionChannelType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;

/** HAPI looks both beans up itself, so only the running application shows that it really uses ours. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = {Application.class}, properties = {
		"spring.datasource.url=jdbc:h2:mem:dbsubscriptionerror",
		"hapi.fhir.fhir_version=r4",
		"hapi.fhir.mdm_enabled=false",
		"hapi.fhir.cr_enabled=false",
		"hapi.fhir.subscription.resthook_enabled=true",
		"hapi.fhir.subscription.websocket_enabled=false",
		"spring.main.allow-bean-definition-overriding=true"
})
class SubscriptionErrorWiringTest {

	@Autowired
	private SubscriptionMatchingListener matchingListener;

	@Autowired
	private SubscriptionDeliveryListenerFactory deliveryListenerFactory;

	@Test
	void hapisMatchingLoopUsesTheErrorIsolatingMatcher() {
		assertThat(ReflectionTestUtils.getField(matchingListener, "mySubscriptionMatcher"))
				.isInstanceOf(ErrorIsolatingSubscriptionMatcher.class);
	}

	@Test
	void hapiDeliversThroughANewKoppeltaalRestHookSubscriberEachTime() {
		var first = deliveryListenerFactory.createDeliveryListener(CanonicalSubscriptionChannelType.RESTHOOK);
		var second = deliveryListenerFactory.createDeliveryListener(CanonicalSubscriptionChannelType.RESTHOOK);

		assertThat(first).get().isInstanceOf(KoppeltaalRestHookSubscriber.class);
		assertThat(second).get().isNotSameAs(first.get());
	}
}
