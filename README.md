# mod-invoice

Copyright (C) 2019-2023 The Open Library Foundation

This software is distributed under the terms of the Apache License,
Version 2.0. See the file "[LICENSE](LICENSE)" for more information.

## Introduction

This is the Invoice business logic module.

## Additional information

NOTE: Only in case an acquisition unit has to be assigned to the Invoice, it is required that user should have an
extra permission `invoices.acquisitions-units-assignments.create.execute` to create an invoice.

NOTE: Only in case an acquisition units list has to be changed for the Invoice, it is required that user should have an
extra permission `invoices.acquisitions-units-assignments.manage.execute` to update an invoice.

### Integration


#### Data import Kafka consumer

In order to fail the module start-up when data import Kafka consumer creation is failed the one should set 
`dataimport.consumer.verticle.mandatory` variable to `true`.


## Interaction with Kafka


There are several properties that should be set for modules that interact with Kafka: **KAFKA_HOST, KAFKA_PORT, OKAPI_URL, ENV**(unique env ID).
After setup, it is good to check logs in all related modules for errors. Data import consumers and producers work in separate verticles that are set up in RMB's InitAPI for each module. That would be the first place to check deploy/install logs.

**Environment variables** that can be adjusted for this module and default values:
* "_mod.invoice.kafka.DataImportConsumerVerticle.instancesNumber_": 1
* "_mod.invoice.kafka.DataImportConsumer.loadLimit_": 5
* "*mod.invoice.kafka.DataImportConsumerVerticle.maxDistributionNumbe*r": 100
* "_dataimport.consumer.verticle.mandatory_": false       (should be set to true in order to fail the module at start-up if data import Kafka consumer creation failed)

**These variables are relevant for the **Iris** release. Module version: 5.0.0 (5.0.1, 5.0.2, 5.0.3).**

**Additional environment Variables** for 6.1+ versions:   
* "_mod.invoice.kafka.CancelledJobConsumerVerticle.instancesNumber_": 1
* "_mod.invoice.kafka.CancelledJobExecutionConsumer.loadLimit_": 1000

### Kafka consumers in a mixed-version deployment
Several versions of the module can run in one cluster, each serving its own tenants. The consumer groups contain the exact
module id (`mod-invoice-<MODULE_VERSION>`), so every version receives all events, and with the tenant filter enabled it
processes only the events of the tenants entitled to it. The events must have the `x-okapi-tenant` or `folio.tenantId` header.

| Consumer | Consumer group |
|---|---|
| Data import events | `DI_INCOMING_EDIFACT_RECORD_PARSED.<module id>` |
| Cancelled data import jobs | `DI_JOB_CANCELLED.<module id>-<random UUID>`, every module instance receives all events |

A new module version starts with new consumer groups. Both consumers use `earliest`, so a new group also reads the events
that are still retained in the topics. An invoice that was already created from an event is not created again.

| Environment variable | Default value | Description |
|---|---|---|
| `MODULE_VERSION` | Version from `pom.xml` | Exact module version including the CI build number. Must exactly match the `MODULE_VERSION` of the associated sidecar. The default has no build number, so the variable is required when the tenant filter is enabled: the module does not start without it. |
| `OKAPI_URL` | `http://okapi:9130` | URL of the sidecar container, used to look up the entitled tenants. |
| `KAFKA_TENANT_FILTER_ENABLED` | `false` | Set to `true` to enable tenant-aware Kafka filtering. |
| `KAFKA_TENANT_FILTER_TENANT_DISABLED_STRATEGY` | `SKIP` | Strategy applied when a message's tenant is not entitled to this module version. Supported values: `ACCEPT`, `SKIP`, `FAIL`. |
| `KAFKA_TENANT_FILTER_ALL_TENANTS_DISABLED_STRATEGY` | `FAIL` | Strategy applied when no tenants are entitled to this module version. Must be set to `SKIP` in mixed-version environments. |
| `KAFKA_TENANT_FILTER_ENTITLEMENT_REFRESH_INTERVAL_SECONDS` | `900` | Interval, in seconds, for refreshing the entitlement cache from the sidecar. |
| `KAFKA_TENANT_FILTER_ENTITLEMENT_LOOKUP_TIMEOUT_SECONDS` | `5` | Timeout, in seconds, for an entitlement lookup request to the sidecar. |

### Issue tracker

See project [MODINVOICE](https://issues.folio.org/browse/MODINVOICE)
at the [FOLIO issue tracker](https://dev.folio.org/guidelines/issue-tracker).

### Other documentation

Other [modules](https://dev.folio.org/source-code/#server-side) are described,
with further FOLIO Developer documentation at
[dev.folio.org](https://dev.folio.org/)
