package com.transactionapi.service;

import com.transactionapi.model.User;

/** Who is reading a report: admins read every year without a pass; anyone else needs a PAID pass per year. */
public record TaxReportReader(User user, boolean admin) {
}
