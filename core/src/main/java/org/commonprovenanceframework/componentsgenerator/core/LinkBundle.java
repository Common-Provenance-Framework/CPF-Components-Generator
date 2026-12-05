package org.commonprovenanceframework.componentsgenerator.core;

import org.commonprovenanceframework.cpm.constants.CpmAttribute;
import org.commonprovenanceframework.cpm.divided.ordered.CpmOrderedFactory;
import org.commonprovenanceframework.cpm.model.CpmDocument;
import org.commonprovenanceframework.cpm.model.IEdge;
import org.commonprovenanceframework.cpm.model.INode;
import org.commonprovenanceframework.cpm.template.schema.HashAlgorithms;
import org.commonprovenanceframework.cpm.vanilla.CpmProvFactory;
import org.openprovenance.prov.model.Bundle;
import org.openprovenance.prov.model.Element;
import org.openprovenance.prov.model.LangString;
import org.openprovenance.prov.model.Other;
import org.openprovenance.prov.model.QualifiedName;
import org.openprovenance.prov.model.StatementOrBundle;
import org.openprovenance.prov.vanilla.ProvFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

class LinkBundle {
    private static final Logger log = LoggerFactory.getLogger(LinkBundle.class);

    private static final String StoragePrefix = "storage";
    private static final String MetaPrefix = "meta";
    private static final String OrgPrefix = "org";

    public static GeneratedBundle Execute(
        StorageEndpoint storage,
        String organizationId,
        String keyPath,
        String bundleName,
        int branching,
        List<LinkSource> sources,
        String outputFolder,
        boolean createGraph
    ) {
        if (storage == null || storage.baseUrl() == null || keyPath == null) {
            throw new IllegalArgumentException("Storage url base and key path must be set.");
        }
        var storageUrlBase = storage.baseUrl();
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("At least one link source must be set.");
        }
        if (branching <= 0) {
            throw new IllegalArgumentException("Branching must be a positive integer.");
        }

        var pF = new ProvFactory();
        var cPF = new CpmProvFactory(pF);
        var serializer = new CustomSerializer();
        var metaUrl = storage.metaNamespace();

        var backwardConnectors = new ArrayList<ForwardConnectorMetadata>();
        var redundantConnectors = new ArrayList<ForwardConnectorMetadata>();
        var derivations = new HashMap<QualifiedName, List<QualifiedName>>();
        var resolved = new ArrayList<ResolvedSource>();

        for (LinkSource source : sources) {
            if (source.organizationId() == null || source.bundleId() == null) {
                throw new IllegalArgumentException("Source organization id and bundle id must be set.");
            }
            var fromStorage = source.storage() == null ? storage : source.storage();
            if (fromStorage.baseUrl() == null) {
                throw new IllegalArgumentException("Source storage base url must be set.");
            }
            var fromStorageUrl = fromStorage.documentsNamespace(source.organizationId());

            var fromDocument = ProvenanceStorageClient.getDocument(
                fromStorage.baseUrl(), source.organizationId(), source.bundleId());
            var fromCpm = new CpmDocument(fromDocument.getDocument(), pF, cPF, new CpmOrderedFactory());

            INode fromConnector = fromCpm.getForwardConnectors().stream()
                .filter(fc -> source.connectorId() == null
                    || fc.getId().getLocalPart().equals(source.connectorId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                    "No forward connector " + source.connectorId()
                        + " in " + source.organizationId() + "/" + source.bundleId()));

            var sameStorage = fromStorage.namespaceUrl().equals(storage.namespaceUrl());
            backwardConnectors.add(new ForwardConnectorMetadata(
                fromConnector.getId(),
                pF.newQualifiedName(fromStorageUrl, source.bundleId(),
                    StoragePrefix + "_" + source.organizationId()),
                pF.newQualifiedName(fromStorage.metaNamespace(), source.bundleId() + "_meta",
                    prefix(MetaPrefix, source.organizationId(), sameStorage)),
                fromDocument.getHash(),
                HashAlgorithms.SHA256,
                pF.newQualifiedName(fromStorage.organizationsNamespace(), source.organizationId(),
                    prefix(OrgPrefix, source.organizationId(), sameStorage))
            ));
            if (source.redundancy() == Redundancy.BACKWARD) {
                var pending = new ArrayDeque<INode>(List.of(fromConnector));
                var copied = new HashSet<QualifiedName>();
                while (!pending.isEmpty()) {
                    var derived = pending.pop();
                    var derivedFrom = derivationSources(fromCpm, derived);
                    if (!derivedFrom.isEmpty()) {
                        derivations.put(derived.getId(), derivedFrom.stream().map(INode::getId).toList());
                    }
                    for (var connector : derivedFrom) {
                        if (copied.add(connector.getId())) {
                            redundantConnectors.add(duplicate(pF, connector, storage));
                            pending.push(connector);
                        }
                    }
                }
            }
            var versionCpm = source.versionBundleId().equals(source.bundleId())
                ? fromCpm
                : new CpmDocument(ProvenanceStorageClient.getDocument(
                    fromStorage.baseUrl(), source.organizationId(), source.versionBundleId()).getDocument(),
                    pF, cPF, new CpmOrderedFactory());
            resolved.add(new ResolvedSource(source, fromStorage, versionCpm, fromConnector));
        }

        var generator = new ComponentGenerator(storage, organizationId);
        var newDocument = generator.createBundle(bundleName, branching, backwardConnectors, redundantConnectors, derivations);
        var newDocumentJson = serializer.createProvStorageJson(newDocument.toDocument());

        ProvenanceStorageClient.storeDocument(
            storageUrlBase,
            newDocumentJson,
            newDocument.getBundleId().getLocalPart(),
            organizationId,
            keyPath,
            false
        );

        var sourceVersions = new LinkedHashMap<String, String>();
        for (ResolvedSource source : resolved) {
            if (source.source().keyPath() == null) {
                continue;
            }
            var receiverBundleId = newDocument.getBundleId();
            var sameStorage = source.storage().namespaceUrl().equals(storage.namespaceUrl());
            var receiver = pF.newQualifiedName(
                receiverBundleId.getNamespaceURI(),
                receiverBundleId.getLocalPart(),
                StoragePrefix + "_" + organizationId);
            var receiverMeta = pF.newQualifiedName(metaUrl, bundleName + "_meta",
                prefix(MetaPrefix, organizationId, sameStorage));
            var receiverAgent = pF.newQualifiedName(storage.organizationsNamespace(), organizationId,
                prefix(OrgPrefix, organizationId, sameStorage));

            var referencedBundle = generator.addSpecializedForwardConnector(
                source.document(),
                source.connector(),
                receiver,
                receiverMeta,
                CustomSerializer.ProvStorageJsonHash(newDocumentJson),
                receiverAgent
            );

            var bundle = (Bundle) referencedBundle.getStatementOrBundle().getFirst();
            if (bundle.getNamespace() != null) {
                bundle.getNamespace().register(receiver.getPrefix(), receiver.getNamespaceURI());
                if (!sameStorage) {
                    bundle.getNamespace().register(receiverMeta.getPrefix(), receiverMeta.getNamespaceURI());
                    bundle.getNamespace().register(receiverAgent.getPrefix(), receiverAgent.getNamespaceURI());
                }
            }
            var currentId = bundle.getId();
            bundle.setId(pF.newQualifiedName(
                currentId.getNamespaceURI(),
                currentId.getLocalPart().split("-v")[0] + "-v" + System.currentTimeMillis(),
                currentId.getPrefix()));

            ProvenanceStorageClient.storeDocument(
                source.storage().baseUrl(),
                serializer.createProvStorageJson(referencedBundle),
                bundle.getId().getLocalPart(),
                source.source().organizationId(),
                source.source().keyPath(),
                false
            );
            sourceVersions.put(source.source().bundleId(), bundle.getId().getLocalPart());
            log.info("Stored version '{}' of bundle '{}' with a forward link",
                bundle.getId().getLocalPart(), source.source().bundleId());
        }

        if (outputFolder != null) {
            ComponentGenerator.exportDocument(newDocument.toDocument(), outputFolder + newDocument.getBundleId().getLocalPart(), createGraph);
        }

        log.info("Linked bundle '{}' to {} source(s)", newDocument.getBundleId().getLocalPart(), sources.size());

        return new GeneratedBundle(
            bundleName,
            newDocument.getBundleId().getLocalPart(),
            newDocument.getForwardConnectors().stream().map(fc -> fc.getId().getLocalPart()).toList(),
            sourceVersions);
    }

    // A document's own prefixes already name its storage, so another storage needs prefixes of its own.
    private static String prefix(String prefix, String organizationId, boolean sameStorage) {
        return sameStorage ? prefix : prefix + "_" + organizationId;
    }

    private static List<INode> derivationSources(CpmDocument document, INode derived) {
        var causes = edgesFrom(derived, StatementOrBundle.Kind.PROV_DERIVATION).stream()
            .map(edge -> edge.getCause().getId())
            .toList();
        return document.getBackwardConnectors().stream()
            .filter(connector -> causes.contains(connector.getId()))
            .toList();
    }

    private static ForwardConnectorMetadata duplicate(ProvFactory pF, INode connector, StorageEndpoint storage) {
        var element = connector.getElements().getFirst();
        var agent = edgesFrom(connector, StatementOrBundle.Kind.PROV_ATTRIBUTION).stream()
            .map(edge -> edge.getCause().getId())
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "Backward connector " + connector.getId().getLocalPart() + " is attributed to no agent"));
        var organizationId = agent.getLocalPart();
        var bundleId = (QualifiedName) attribute(element, CpmAttribute.REFERENCED_BUNDLE_ID);
        var metaId = (QualifiedName) attribute(element, CpmAttribute.REFERENCED_META_BUNDLE_ID);
        return new ForwardConnectorMetadata(
            connector.getId(),
            pF.newQualifiedName(bundleId.getNamespaceURI(), bundleId.getLocalPart(),
                StoragePrefix + "_" + organizationId),
            pF.newQualifiedName(metaId.getNamespaceURI(), metaId.getLocalPart(),
                prefix(MetaPrefix, organizationId, metaId.getNamespaceURI().equals(storage.metaNamespace()))),
            text(attribute(element, CpmAttribute.REFERENCED_BUNDLE_HASH_VALUE)),
            HashAlgorithms.valueOf(text(attribute(element, CpmAttribute.HASH_ALG))),
            pF.newQualifiedName(agent.getNamespaceURI(), organizationId,
                prefix(OrgPrefix, organizationId, agent.getNamespaceURI().equals(storage.organizationsNamespace())))
        );
    }

    private static List<IEdge> edgesFrom(INode node, StatementOrBundle.Kind kind) {
        return node.getAllEdges().stream()
            .filter(edge -> edge.getKind() == kind && edge.getEffect() != null && edge.getCause() != null)
            .filter(edge -> node.getId().equals(edge.getEffect().getId()))
            .toList();
    }

    private static Object attribute(Element element, CpmAttribute attribute) {
        return element.getOther().stream()
            .filter(other -> other.getElementName().getLocalPart().equals(attribute.toString()))
            .map(Other::getValue)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(
                "Backward connector " + element.getId().getLocalPart() + " carries no " + attribute));
    }

    private static String text(Object value) {
        return value instanceof LangString string ? string.getValue() : value.toString();
    }

    private record ResolvedSource(LinkSource source, StorageEndpoint storage, CpmDocument document, INode connector) {
    }
}
