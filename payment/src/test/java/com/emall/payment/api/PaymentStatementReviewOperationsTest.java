package com.emall.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.emall.common.operations.OperationAuditRecord;
import com.emall.common.operations.OperationAuditRepository;
import com.emall.payment.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PaymentStatementReviewOperationsTest {
    @Test
    void deniesUnapprovedReviewAndAuditsTheApprovedStatementAndPaymentPair() {
        var service = mock(PaymentService.class);
        var audits = mock(OperationAuditRepository.class);
        var controller = new PaymentOperationsController(null, null, service, audits, "secret", true);
        assertThatThrownBy(
                () -> controller.reviewStatement(71, 72, "secret", "operator", "trace", "sre", null, "sa:ops"))
                .hasMessageContaining("approval");
        verifyNoInteractions(service, audits);

        var result = controller.reviewStatement(71, 72, "secret", "operator", "trace", "sre", "APR-9", "sa:ops");
        assertThat(result.data().affected()).isEqualTo(1);
        verify(service).reviewStatement(71, 72);
        var event = ArgumentCaptor.forClass(OperationAuditRecord.class);
        verify(audits).save(event.capture());
        assertThat(event.getValue().parameterDigest()).isEqualTo("statementId=71,paymentId=72");
        assertThat(event.getValue().approvalId()).isEqualTo("APR-9");
        assertThat(event.getValue().operator()).isEqualTo("operator");
    }
}
