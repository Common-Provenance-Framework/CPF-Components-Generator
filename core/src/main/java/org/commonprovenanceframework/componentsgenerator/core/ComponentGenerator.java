package org.commonprovenanceframework.componentsgenerator.core;

import org.commonprovenanceframework.cpm.constants.CpmType;
import org.commonprovenanceframework.cpm.divided.ordered.CpmOrderedFactory;
import org.commonprovenanceframework.cpm.model.CpmDocument;
import org.commonprovenanceframework.cpm.model.ICpmProvFactory;
import org.commonprovenanceframework.cpm.model.INode;
import org.commonprovenanceframework.cpm.template.mapper.TemplateProvMapper;
import org.commonprovenanceframework.cpm.template.schema.*;
import org.commonprovenanceframework.cpm.vanilla.CpmProvFactory;
import org.openprovenance.prov.interop.InteropFramework;
import org.openprovenance.prov.model.*;
import org.openprovenance.prov.model.interop.Formats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

class ComponentGenerator {
    private static final Logger log = LoggerFactory.getLogger(ComponentGenerator.class);

    private final String CpmNamespaceUrl = "https://www.commonprovenancemodel.org/cpm-namespace-v1-0/";
    private final String CpmPrefix = "cpm";
    private final String CpmSpecVersion = "1.0";
    private final String MetaUrl;
    private final String MetaPrefix = "meta";
    private final String StorageUrl;
    private final String StoragePrefix = "storage";
    private final String OrgUrl;
    private final String OrgPrefix = "org";
    private final String OrgId;

    private final ProvFactory pF;
    private final ICpmProvFactory cPF;
    private final TemplateProvMapper templateProvMapper;

    public ComponentGenerator(StorageEndpoint storage, String orgId) {
        MetaUrl = storage.metaNamespace();
        StorageUrl = storage.documentsNamespace(orgId);
        OrgUrl = storage.organizationsNamespace();
        OrgId = orgId;

        pF = new org.openprovenance.prov.vanilla.ProvFactory();
        cPF = new CpmProvFactory(pF);
        templateProvMapper = new TemplateProvMapper(cPF);
    }

    public QualifiedName organization() {
        return pF.newQualifiedName(OrgUrl, OrgId, OrgPrefix);
    }

    public CpmDocument createBundle(
        String bundleName,
        int fcCount,
        List<ForwardConnectorMetadata> bcs,
        List<ForwardConnectorMetadata> rbcs,
        Map<QualifiedName, List<QualifiedName>> mappings
    ) {
        TraversalInformation ti = new TraversalInformation();
        ti.setPrefixes(Map.of(CpmPrefix, CpmNamespaceUrl, StoragePrefix, StorageUrl, MetaPrefix, MetaUrl, OrgPrefix, OrgUrl));
        ti.setBundleName(pF.newQualifiedName(StorageUrl, bundleName, StoragePrefix));

        if (fcCount <= 0) {
            throw new IllegalArgumentException("outputCount must be greater than 0");
        }

        // Generate forward connectors
        var forwardConnectors = new ArrayList<ForwardConnector>();
        for (int i = 0; i < fcCount; i++) {
            var localPart = fcCount != 1 ? bundleName + "-connector-" + i : bundleName + "-connector";
            QualifiedName fcID = pF.newQualifiedName(CpmNamespaceUrl, localPart, CpmPrefix);
            var forwardConnector = new ForwardConnector(fcID);
            forwardConnectors.add(forwardConnector);
        }
        ti.setForwardConnectors(forwardConnectors);

        // Generate backward connectors
        var backwardConnectors = bcs.stream().map(data -> {
            var bcAgentId = data.getOrganization();
            var agents = ti.getSenderAgents();
            if (agents.stream().filter(a -> a.getId().equals(bcAgentId)).findAny().isEmpty()) {
                var bcAgent = new SenderAgent(bcAgentId);
                agents.add(bcAgent);
            }

            var previousBundleFc = data.getConnectorId();
            var bc = new BackwardConnector(previousBundleFc);
            bc.setAttributedTo(new ConnectorAttributed(bcAgentId));
            for (var fc : forwardConnectors) {
                if (fc.getDerivedFrom() == null) {
                    fc.setDerivedFrom(new ArrayList<>());
                }
                fc.getDerivedFrom().add(previousBundleFc);
            }

            bc.setReferencedBundleId(data.getReferenceBundleId());
            bc.setReferencedMetaBundleId(data.getReferenceMetaBundleId());
            bc.setReferencedBundleSpecV(CpmSpecVersion);
            bc.setReferencedMetaBundleSpecV(CpmSpecVersion);
            bc.setReferencedBundleHashValue(data.getReferenceBundleHash());
            bc.setHashAlg(data.getReferenceBundleHashAlgorithm());

            return bc;
        }).toList();
        var allConnectors = new ArrayList<>(backwardConnectors);
        rbcs.forEach(data -> {
            var previousBundleFc = data.getConnectorId();
            var bc = new BackwardConnector(previousBundleFc);

            bc.setReferencedBundleId(data.getReferenceBundleId());
            bc.setReferencedMetaBundleId(data.getReferenceMetaBundleId());
            bc.setReferencedBundleSpecV(CpmSpecVersion);
            bc.setReferencedMetaBundleSpecV(CpmSpecVersion);
            bc.setReferencedBundleHashValue(data.getReferenceBundleHash());
            bc.setHashAlg(data.getReferenceBundleHashAlgorithm());

            var agentId = data.getOrganization();
            bc.setAttributedTo(new ConnectorAttributed(agentId));
            if (ti.getSenderAgents().stream().noneMatch(a -> a.getId().equals(agentId))) {
                var agent = new SenderAgent(agentId);
                ti.getSenderAgents().add(agent);
            }

            allConnectors.add(bc);
        });
        ti.setBackwardConnectors(allConnectors);
        mappings.forEach((key, values) -> {
            var optionalDerived = ti.getBackwardConnectors()
                .stream()
                .filter(bc -> bc.getId().equals(key))
                .findFirst();
            if (optionalDerived.isEmpty()) {
                log.warn("No backward connector found for key '{}' in bundle '{}'", key, bundleName);
                return;
            }
            var derived = optionalDerived.get();
            var derivedFrom = derived.getDerivedFrom() == null ? new ArrayList<QualifiedName>() : derived.getDerivedFrom();
            derivedFrom.addAll(values);
            derived.setDerivedFrom(derivedFrom);
        });

        QualifiedName activityId = pF.newQualifiedName(CpmNamespaceUrl, "activity-" + bundleName, CpmPrefix);
        var mainActivity = new MainActivity(activityId);
        ti.setMainActivity(mainActivity);
        mainActivity.setGenerated(forwardConnectors.stream().map(Connector::getId).toList());
        mainActivity.setUsed(backwardConnectors.stream().map(bc -> new MainActivityUsed(bc.getId())).toList());
        mainActivity.setReferencedMetaBundleId(pF.newQualifiedName(MetaUrl, bundleName + "_meta", MetaPrefix));
        mainActivity.setReferencedMetaBundleSpecV(CpmSpecVersion);

        var currentAgentId = organization();
        var currentAgent = new CurrentAgent(currentAgentId);
        if (ti.getSenderAgents().removeIf(a -> a.getId().equals(currentAgentId))) {
            currentAgent.setAttributes(new ArrayList<>(List.of(pF.newAttribute(
                Attribute.AttributeKind.PROV_TYPE,
                pF.newQualifiedName(CpmNamespaceUrl, CpmType.SENDER_AGENT.toString(), CpmPrefix),
                pF.getName().PROV_QUALIFIED_NAME
            ))));
        }
        ti.setCurrentAgent(currentAgent);
        mainActivity.setAssociatedWith(new ConnectorAttributed(currentAgentId));

        var document = templateProvMapper.toProvDocument(ti);

        // return document;
        return new CpmDocument(document, pF, cPF, new CpmOrderedFactory());
    }

    public Document addSpecializedForwardConnector(CpmDocument cpmDocument, INode connector, QualifiedName referencedBundleId, QualifiedName metaId, String hash, QualifiedName receiverAgentId) {
        var bundleId = cpmDocument.getBundleId();
        var connectorIdLocal = connector.getId().getLocalPart();
        var fc = cpmDocument
            .getForwardConnectors()
            .stream()
            .filter(c -> c.getId().getLocalPart().equals(connectorIdLocal))
            .findFirst()
            .get();

        var spec_fc = new SpecForwardConnector();
        spec_fc.setId(pF.newQualifiedName(CpmNamespaceUrl, connectorIdLocal + "-spec", CpmPrefix));
        spec_fc.setReferencedBundleId(referencedBundleId);
        spec_fc.setReferencedMetaBundleId(metaId);
        spec_fc.setReferencedBundleHashValue(hash);
        spec_fc.setHashAlg(HashAlgorithms.SHA256);
        spec_fc.setSpecializationOf(fc.getId());
        spec_fc.setReferencedBundleSpecV(CpmSpecVersion);
        spec_fc.setReferencedMetaBundleSpecV(CpmSpecVersion);
        spec_fc.setProvenanceServiceUri(StorageUrl);
        spec_fc.setAttributedTo(new ConnectorAttributed(receiverAgentId));

        var document = cpmDocument.toDocument();
        var bundle = ((Bundle) document.getStatementOrBundle().getFirst());
        bundle.getStatement().addAll(connectorStatements(templateProvMapper, bundleId, List.of(), List.of(spec_fc)));
        var receiverType = pF.newQualifiedName(CpmNamespaceUrl, CpmType.RECEIVER_AGENT.toString(), CpmPrefix);
        var existingAgent = bundle.getStatement().stream()
            .filter(statement -> statement instanceof Agent agent && agent.getId().equals(receiverAgentId))
            .map(Agent.class::cast)
            .findFirst();
        if (existingAgent.isEmpty()) {
            bundle.getStatement().addAll(templateProvMapper.toStatementsStream(new ReceiverAgent(receiverAgentId)).toList());
        } else if (existingAgent.get().getType().stream().noneMatch(type -> receiverType.equals(type.getValue()))) {
            pF.addType(existingAgent.get(), receiverType);
        }
        var originalLocalPartPrefix = bundleId.getLocalPart().split("-v")[0];
        bundle.setId(pF.newQualifiedName(bundleId.getNamespaceURI(), originalLocalPartPrefix + "-v" + System.currentTimeMillis(), bundleId.getPrefix()));

        return document;
    }

    static List<Statement> connectorStatements(
        TemplateProvMapper templateProvMapper,
        QualifiedName bundleName,
        List<ForwardConnector> forwardConnectors,
        List<SpecForwardConnector> specForwardConnectors
    ) {
        var ti = new TraversalInformation();
        ti.setBundleName(bundleName);
        ti.setForwardConnectors(forwardConnectors);
        ti.setSpecForwardConnectors(specForwardConnectors);

        var document = templateProvMapper.toProvDocument(ti);
        return ((Bundle) document.getStatementOrBundle().getFirst()).getStatement();
    }

    public static void exportDocument(Document document, String path, boolean createSvg) {
        var jsonFile = Path.of(path + ".json");
        try {
            Files.createDirectories(jsonFile.getParent());
        } catch (Exception e) {
            throw new RuntimeException("Unable to create directory");
        }

        InteropFramework interop = new InteropFramework();
        interop.writeDocument(path + ".json", document, Formats.ProvFormat.JSON);
        if (createSvg) {
            interop.writeDocument(path + ".svg", document);
        }

        var bundleId = ((Bundle) document.getStatementOrBundle().getFirst()).getId();
        log.info("Document '{}' saved to '{}'", bundleId.getLocalPart(), path);
    }
}
