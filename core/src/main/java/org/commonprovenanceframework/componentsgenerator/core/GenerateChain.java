package org.commonprovenanceframework.componentsgenerator.core;

import org.commonprovenanceframework.cpm.constants.CpmAttribute;
import org.commonprovenanceframework.cpm.divided.ordered.CpmOrderedFactory;
import org.commonprovenanceframework.cpm.model.CpmDocument;
import org.commonprovenanceframework.cpm.template.mapper.TemplateProvMapper;
import org.commonprovenanceframework.cpm.template.schema.ForwardConnector;
import org.commonprovenanceframework.cpm.template.schema.HashAlgorithms;
import org.commonprovenanceframework.cpm.template.schema.SpecForwardConnector;
import org.commonprovenanceframework.cpm.vanilla.CpmProvFactory;
import org.openprovenance.prov.model.Bundle;
import org.openprovenance.prov.model.QualifiedName;
import org.openprovenance.prov.model.Statement;
import org.openprovenance.prov.vanilla.ProvFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

class GenerateChain {
    private static final Logger log = LoggerFactory.getLogger(GenerateChain.class);

    public static List<GeneratedBundle> Execute(
            int provenanceChainLength,
            int branching,
            String bundleNameBase,
            String organizationId,
            StorageEndpoint storage,
            String keyPath,
            String outputFolder,
            boolean createGraph
    ) {
        if (storage == null) {
            throw new RuntimeException("Storage must be set, its namespace url is part of every identifier.");
        }
        var storageUrlBase = storage.baseUrl();

        if (provenanceChainLength <= 0) {
            throw new RuntimeException("Provenance chain length must be a positive integer");
        }

        if (branching <= 0) {
            throw new RuntimeException("Branching must be a positive integer");
        }

        if (storageUrlBase == null && outputFolder == null) {
            throw new RuntimeException("Storage url base or output folder must be set.");
        }

        if (storageUrlBase != null && keyPath == null) {
            throw new RuntimeException("Key path must be set if storage url base is set.");
        }

        var metaPrefix = "meta";
        var metaUrl = storage.metaNamespace();

        var pF = new ProvFactory();
        var cPF = new CpmProvFactory(pF);
        var templateProvMapper = new TemplateProvMapper(cPF);
        var serializer = new CustomSerializer();

        // Mapping of backward connector and forward connector derived from it
        var connectorDerivationMapping = new HashMap<QualifiedName, List<QualifiedName>>();

        var previousConnectors = new ArrayList<ForwardConnectorMetadata>();
        var redundantConnectors = new ArrayList<ForwardConnectorMetadata>();

        var bundles = new HashMap<QualifiedName, CpmDocument>();

        for (int i = 0; i < provenanceChainLength; i++) {
            log.debug("Starting index: {}", i);
            var documentGenerator = new ComponentGenerator(storage, organizationId);
            var doc = documentGenerator.createBundle(
                    provenanceChainLength == 1 ? bundleNameBase : bundleNameBase + i,
                    i == 0 ? branching : 1,
                    previousConnectors,
                    redundantConnectors,
                    connectorDerivationMapping
            );
            var documentJson = serializer.createProvStorageJson(doc.toDocument());
            bundles.put(doc.getBundleId(), doc);
            redundantConnectors.addAll(previousConnectors);

            if (outputFolder != null) {
                var path = outputFolder + doc.getBundleId().getLocalPart();
                ComponentGenerator.exportDocument(doc.toDocument(), path, createGraph);
            }

            if (storageUrlBase != null) {
                ProvenanceStorageClient.storeDocument(
                        storageUrlBase,
                        documentJson,
                        doc.getBundleId().getLocalPart(),
                        organizationId,
                        keyPath,
                        false
                );
            }

            // Add specialized forward connectors to referenced bundle(s)
            var previousConnectorsIds = previousConnectors.stream().map(ForwardConnectorMetadata::getConnectorId).toList();
            var nonRedundantBcs = doc.getBackwardConnectors().stream()
                    .filter(bc -> previousConnectorsIds.contains(bc.getId()))
                    .toList();

            for (var bc : nonRedundantBcs) {
                var originalId = (QualifiedName) bc.getElements().getFirst().getOther()
                        .stream()
                        .filter(o -> o.getElementName().getLocalPart().equals(CpmAttribute.REFERENCED_BUNDLE_ID.toString()))
                        .findFirst().get().getValue();
                var referencedBundleId = bundles.get(originalId).getBundleId();

                var cpmDocument = bundles.get(originalId);
                var referencedBundle = documentGenerator.addSpecializedForwardConnector(
                        cpmDocument,
                        bc,
                        doc.getBundleId(),
                        pF.newQualifiedName(metaUrl, doc.getBundleId().getLocalPart() + "_meta", metaPrefix),
                        CustomSerializer.ProvStorageJsonHash(documentJson),
                        documentGenerator.organization()
                );
                var referenceBundleJson = serializer.createProvStorageJson(referencedBundle);

                if (outputFolder != null) {
                    var path = outputFolder + originalId.getLocalPart();
                    ComponentGenerator.exportDocument(referencedBundle, path, createGraph);
                }

                if (storageUrlBase != null) {
                    ProvenanceStorageClient.storeDocument(
                            storageUrlBase,
                            referenceBundleJson,
                            referencedBundleId.getLocalPart(),
                            organizationId,
                            keyPath,
                            true
                    );
                }
                bundles.put(originalId, new CpmDocument(referencedBundle, pF, cPF, new CpmOrderedFactory()));
            }

            if (!previousConnectors.isEmpty() && !doc.getForwardConnectors().isEmpty()) {
                for (var fc : doc.getForwardConnectors()) {
                    for (var bc : previousConnectors) {
                        if (connectorDerivationMapping.containsKey(fc.getId())) {
                            connectorDerivationMapping.get(fc.getId()).add(bc.getConnectorId());
                        } else {
                            var list = new ArrayList<QualifiedName>();
                            list.add(bc.getConnectorId());
                            connectorDerivationMapping.put(fc.getId(), list);
                        }
                    }
                }
            }
            previousConnectors.clear();

            for (var fc : doc.getForwardConnectors()) {
                previousConnectors.add(
                        new ForwardConnectorMetadata(
                                fc.getId(),
                                doc.getBundleId(),
                                pF.newQualifiedName(metaUrl, doc.getBundleId().getLocalPart() + "_meta", metaPrefix),
                                CustomSerializer.ProvStorageJsonHash(documentJson),
                                HashAlgorithms.SHA256,
                                documentGenerator.organization()
                        )
                );
            }
        }
        redundantConnectors.addAll(previousConnectors);

        log.debug("Finished creating base documents.");

        // Add redundant forward connectors
        var reverseConnectorDerivation = reverseMapping(connectorDerivationMapping);
        for (var entry : bundles.entrySet()) {
            var bundleId = entry.getKey();
            var cpmDocument = entry.getValue();

            var statements = new ArrayList<Statement>();
            var created = new HashSet<QualifiedName>();
            cpmDocument.getForwardConnectors().forEach(fc -> {
                var connectedFc = fc.getId();

                while (reverseConnectorDerivation.containsKey(connectedFc)
                        && !created.contains(reverseConnectorDerivation.get(connectedFc))) {
                    var nextId = reverseConnectorDerivation.get(connectedFc);

                    // Skip creation of redundant fc pointing to subsequent component
                    if (connectedFc.equals(fc.getId())) {
                        if (reverseConnectorDerivation.containsKey(nextId)) {
                            nextId = reverseConnectorDerivation.get(nextId);
                        } else {
                            break;
                        }
                    }

                    if (!created.contains(nextId)) {
                        QualifiedName finalNextId = nextId;
                        var metadataOptional = redundantConnectors
                                .stream()
                                .filter(c -> c.getConnectorId().equals(finalNextId))
                                .findFirst();
                        if (metadataOptional.isEmpty()) {
                            throw new RuntimeException("Could not find redundant connector for " + nextId);
                        }

                        var metadata = metadataOptional.get();
                        var redundantFc = new ForwardConnector(nextId);

                        var specRedundantFcId = pF.newQualifiedName(
                                nextId.getNamespaceURI(),
                                nextId.getLocalPart() + "-spec",
                                nextId.getPrefix()
                        );
                        var specRedundantFc = new SpecForwardConnector(specRedundantFcId);
                        if (bundles.containsKey(metadata.getReferenceBundleId())) {
                            var updatedId = bundles.get(metadata.getReferenceBundleId()).getBundleId();
                            specRedundantFc.setReferencedBundleId(updatedId);
                        } else {
                            specRedundantFc.setReferencedBundleId(metadata.getReferenceBundleId());
                        }
                        specRedundantFc.setReferencedBundleId(metadata.getReferenceBundleId());
                        specRedundantFc.setReferencedMetaBundleId(metadata.getReferenceMetaBundleId());
                        specRedundantFc.setReferencedBundleHashValue(metadata.getReferenceBundleHash());
                        specRedundantFc.setHashAlg(HashAlgorithms.SHA256);
                        specRedundantFc.setSpecializationOf(nextId);

                        statements.addAll(ComponentGenerator.connectorStatements(
                                templateProvMapper,
                                cpmDocument.getBundleId(),
                                List.of(redundantFc),
                                List.of(specRedundantFc)
                        ));
                    }
                    var wasDerivedFrom = pF.newWasDerivedFrom(nextId, connectedFc);
                    statements.add(wasDerivedFrom);

                    created.add(nextId);
                    connectedFc = nextId;
                }
            });

            if (statements.isEmpty()) {
                continue;
            }

            var doc = cpmDocument.toDocument();
            var bundle = (Bundle) doc.getStatementOrBundle().getFirst();
            bundle.getStatement().addAll(statements);
            var fullBundleId = bundle.getId();

            var originalLocalPartPrefix = fullBundleId.getLocalPart().split("-v")[0];
            var newId = pF.newQualifiedName(
                    fullBundleId.getNamespaceURI(),
                    originalLocalPartPrefix + "-v" + System.currentTimeMillis(),
                    fullBundleId.getPrefix()
            );
            bundle.setId(newId);
            var docJson = serializer.createProvStorageJson(doc);

            if (storageUrlBase != null) {
                ProvenanceStorageClient.storeDocument(
                        storageUrlBase,
                        docJson,
                        bundleId.getLocalPart(),
                        organizationId,
                        keyPath,
                        true
                );
            }

            if (outputFolder != null) {
                var path = outputFolder + entry.getKey().getLocalPart();
                ComponentGenerator.exportDocument(doc, path, createGraph);
            }
            bundles.put(entry.getKey(), new CpmDocument(doc, pF, cPF, new CpmOrderedFactory()));
        }

        var result = new ArrayList<GeneratedBundle>();
        bundles.forEach((k, v) -> {
            log.info("The most recent bundle id for '{}' is '{}'", k.getLocalPart(), v.getBundleId().getLocalPart());
            result.add(new GeneratedBundle(
                    k.getLocalPart(),
                    v.getBundleId().getLocalPart(),
                    v.getForwardConnectors().stream().map(fc -> fc.getId().getLocalPart()).toList(),
                    Map.of()));
        });
        return List.copyOf(result);
    }

    private static HashMap<QualifiedName, QualifiedName> reverseMapping(HashMap<QualifiedName, List<QualifiedName>> map) {
        var result = new HashMap<QualifiedName, QualifiedName>();
        for (var entry : map.entrySet()) {
            entry.getValue().forEach(q -> result.put(q, entry.getKey()));
        }

        return result;
    }
}
