package com.emall.order.payment;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.mybatis.spring.SqlSessionTemplate;

public final class PaymentBindingFixture {
    private PaymentBindingFixture() {
    }

    public static void register(MybatisConfiguration configuration) {
        configuration.addMapper(OrderPaymentConfirmationMapper.class);
    }

    public static OrderPaymentConfirmationRepository repository(SqlSessionTemplate session) {
        return new MybatisPlusOrderPaymentConfirmationRepository(
                session.getMapper(OrderPaymentConfirmationMapper.class));
    }
}
