package com.yourorg.main;

import java.nio.file.Path;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.validation.SchemaFactory;
import org.w3c.dom.*;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;

/** Strict BPSim 2.0 adapter supporting constant values and Slice 1 stochastic distributions. Never evaluates vendor expressions as XPath. */
public final class BpsimInput {
 private static final String NS="http://www.bpsim.org/schemas/2.0";
 private BpsimInput() {}
 /** Total BPSim duration includes warmup; JaamSim RunDuration excludes it. */
 public record ScenarioSettings(Double durationSeconds, double warmupSeconds, int seed, int replications) {
  public double runSeconds(double fallbackTotalSeconds) {
   double total=durationSeconds==null?fallbackTotalSeconds:durationSeconds;
   if(!Double.isFinite(total)||total<=0||warmupSeconds>=total)
    throw new IllegalArgumentException("BPSim Duration must be positive and greater than Warmup");
   return total-warmupSeconds;
  }
 }
 static List<Element> children(Element e) {
  List<Element> out=new ArrayList<>();
  for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling()) if(n instanceof Element) out.add((Element)n);
  return out;
 }
 static List<Element> valueChildren(Element parameter) {
  List<Element> out=new ArrayList<>();
  for(Element c:children(parameter)) if(!"ResultRequest".equals(c.getLocalName())) out.add(c);
  return out;
 }
 static List<String> resultRequests(Element parameter) {
  List<String> out=new ArrayList<>();
  for(Element c:children(parameter)) {
   if("ResultRequest".equals(c.getLocalName())) {
    String txt=c.getTextContent()==null?"":c.getTextContent().trim();
    if(!txt.isEmpty()) out.add(txt);
   }
  }
  return out;
 }
 static void allowed(Element e, String... names) {
  Set<String> set=Set.of(names);
  for(Element c:children(e)) if(!NS.equals(c.getNamespaceURI()) || !set.contains(c.getLocalName())) throw new IllegalArgumentException("Unsupported BPSim execution feature: "+c.getTagName());
 }
 static double factor(String unit) {
  return switch(unit) {case "ms"->.001; case "s"->1; case "min"->60; case "hour"->3600; case "day"->86400; default->throw new IllegalArgumentException("Unsupported time unit: "+unit);};
 }
 static void rejectDynamicAttributes(Element v) {
  if(v.hasAttribute("validFor")||v.hasAttribute("result")||v.hasAttribute("instance")||v.hasAttribute("resultTimeStamp"))
   throw new IllegalArgumentException("Calendar/result values are not executable yet");
 }
 static double value(Element parameter,String base,boolean count) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException("Exactly one constant value is supported: "+parameter.getTagName());
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  double x;
  if(type.equals("DurationParameter")&&!count) x=java.time.Duration.parse(v.getAttribute("value")).toNanos()/1e9;
  else {
   if(!(type.equals("NumericParameter")||(!count&&type.equals("FloatingParameter")))) throw new IllegalArgumentException("Unsupported constant type: "+type);
   x=Double.parseDouble(v.getAttribute("value"));
   if(!count) x*=factor(v.hasAttribute("timeUnit")?v.getAttribute("timeUnit"):base);
  }
  if(!Double.isFinite(x)||x<0) throw new IllegalArgumentException("Parameter must be finite and nonnegative");
  return x;
 }
 static double probability(Element parameter) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException("Probability requires exactly one constant");
  Element v=values.get(0);
  if(v.hasAttribute("timeUnit") || !Set.of("NumericParameter","FloatingParameter").contains(v.getLocalName()))
   throw new IllegalArgumentException("Probability requires a dimensionless numeric or floating constant");
  double p=value(parameter,"s",false);
  if(p>1) throw new IllegalArgumentException("Probability must be between 0 and 1");
  return p;
 }
 private static double attrDouble(Element e, String name) {
  if(!e.hasAttribute(name)) throw new IllegalArgumentException("Missing distribution attribute "+name+" on "+e.getLocalName());
  double v=Double.parseDouble(e.getAttribute(name));
  if(!Double.isFinite(v)) throw new IllegalArgumentException("Non-finite distribution attribute "+name+" on "+e.getLocalName());
  return v;
 }
 private static EObject create(EPackage pkg, String type) {
  return pkg.getEFactoryInstance().create((EClass)pkg.getEClassifier(type));
 }
 @SuppressWarnings("unchecked")
 private static void addParam(EPackage pkg, EObject dist, String name, double value, String unit) {
  EObject p=create(pkg,"BpsimDistributionParam");
  p.eSet(p.eClass().getEStructuralFeature("name"),name);
  p.eSet(p.eClass().getEStructuralFeature("value"),value);
  p.eSet(p.eClass().getEStructuralFeature("unit"),unit);
  ((List<EObject>)dist.eGet(dist.eClass().getEStructuralFeature("params"))).add(p);
 }
 private static EObject makeDist(EPackage pkg, String name, String kind, String unit) {
  EObject dist=create(pkg,"BpsimDistribution");
  dist.eSet(dist.eClass().getEStructuralFeature("name"),name);
  dist.eSet(dist.eClass().getEStructuralFeature("kind"),kind);
  dist.eSet(dist.eClass().getEStructuralFeature("unit"),unit);
  return dist;
 }
 /** Parses either a constant scalar (Double) or a BPSim distribution (BpsimDistribution EObject). */
 static Object parseTimeOrDist(EPackage bpmnPkg, Element parameter, String base, String distName, boolean requirePositive, boolean dimensionless) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException("Expected one parameter value in "+parameter.getTagName());
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  if(Set.of("NumericParameter","FloatingParameter","DurationParameter").contains(type)) {
   if(dimensionless && v.hasAttribute("timeUnit"))
    throw new IllegalArgumentException(parameter.getTagName()+" must be dimensionless");
   return value(parameter,base,false);
  }
  if(dimensionless && v.hasAttribute("timeUnit"))
   throw new IllegalArgumentException(parameter.getTagName()+" distribution must be dimensionless");
  String distUnit=dimensionless?"DIMENSIONLESS":"TIME";
  String unitStr=v.hasAttribute("timeUnit")?v.getAttribute("timeUnit"):base;
  double f=dimensionless?1.0:factor(unitStr);
  switch(type) {
   case "UniformDistribution": {
    double min=attrDouble(v,"min"), max=attrDouble(v,"max");
    if(min<0 || min>=max) throw new IllegalArgumentException("UniformDistribution requires 0 <= min < max");
    EObject d=makeDist(bpmnPkg,distName,"UNIFORM",distUnit);
    addParam(bpmnPkg,d,"minValue",min*f,distUnit);
    addParam(bpmnPkg,d,"maxValue",max*f,distUnit);
    return d;
   }
   case "TriangularDistribution": {
    double min=attrDouble(v,"min"), mode=attrDouble(v,"mode"), max=attrDouble(v,"max");
    if(min<0 || min>mode || mode>max || min>=max)
     throw new IllegalArgumentException("TriangularDistribution requires 0 <= min <= mode <= max and min < max");
    EObject d=makeDist(bpmnPkg,distName,"TRIANGULAR",distUnit);
    addParam(bpmnPkg,d,"minValue",min*f,distUnit);
    addParam(bpmnPkg,d,"mode",mode*f,distUnit);
    addParam(bpmnPkg,d,"maxValue",max*f,distUnit);
    return d;
   }
   case "NormalDistribution": {
    double mean=attrDouble(v,"mean"), std=attrDouble(v,"standardDeviation");
    if(mean<0 || std<=0) throw new IllegalArgumentException("NormalDistribution requires mean >= 0 and standardDeviation > 0");
    EObject d=makeDist(bpmnPkg,distName,"NORMAL",distUnit);
    addParam(bpmnPkg,d,"mean",mean*f,distUnit);
    addParam(bpmnPkg,d,"standardDeviation",std*f,distUnit);
    addParam(bpmnPkg,d,"minValue",0.0,distUnit);
    return d;
   }
   case "TruncatedNormalDistribution": {
    double mean=attrDouble(v,"mean"), std=attrDouble(v,"standardDeviation"), min=attrDouble(v,"min"), max=attrDouble(v,"max");
    if(std<=0 || min<0 || min>=max) throw new IllegalArgumentException("TruncatedNormalDistribution requires standardDeviation > 0 and 0 <= min < max");
    EObject d=makeDist(bpmnPkg,distName,"NORMAL",distUnit);
    addParam(bpmnPkg,d,"mean",mean*f,distUnit);
    addParam(bpmnPkg,d,"standardDeviation",std*f,distUnit);
    addParam(bpmnPkg,d,"minValue",min*f,distUnit);
    addParam(bpmnPkg,d,"maxValue",max*f,distUnit);
    return d;
   }
   case "NegativeExponentialDistribution": {
    double mean=attrDouble(v,"mean");
    if(mean<=0) throw new IllegalArgumentException("NegativeExponentialDistribution requires mean > 0");
    EObject d=makeDist(bpmnPkg,distName,"EXPONENTIAL",distUnit);
    addParam(bpmnPkg,d,"mean",mean*f,distUnit);
    return d;
   }
   case "ErlangDistribution": {
    double mean=attrDouble(v,"mean"), k=attrDouble(v,"k");
    if(mean<=0 || k<1 || k!=Math.rint(k))
     throw new IllegalArgumentException("ErlangDistribution requires mean > 0 and integer k >= 1");
    EObject d=makeDist(bpmnPkg,distName,"ERLANG",distUnit);
    addParam(bpmnPkg,d,"mean",mean*f,distUnit);
    addParam(bpmnPkg,d,"shape",k,"DIMENSIONLESS");
    return d;
   }
   case "GammaDistribution": {
    double shape=attrDouble(v,"shape"), scale=attrDouble(v,"scale");
    if(shape<=0 || scale<=0) throw new IllegalArgumentException("GammaDistribution requires shape > 0 and scale > 0");
    EObject d=makeDist(bpmnPkg,distName,"GAMMA",distUnit);
    addParam(bpmnPkg,d,"mean",shape*scale*f,distUnit);
    addParam(bpmnPkg,d,"shape",shape,"DIMENSIONLESS");
    return d;
   }
   case "BetaDistribution": {
    double shape=attrDouble(v,"shape"), scale=attrDouble(v,"scale");
    if(shape<=0 || scale<=0) throw new IllegalArgumentException("BetaDistribution requires shape > 0 and scale > 0");
    EObject d=makeDist(bpmnPkg,distName,"BETA",distUnit);
    addParam(bpmnPkg,d,"alpha",shape,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"beta",scale,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"scale",f,distUnit);
    return d;
   }
   case "WeibullDistribution": {
    double shape=attrDouble(v,"shape"), scale=attrDouble(v,"scale");
    if(shape<=0 || scale<=0) throw new IllegalArgumentException("WeibullDistribution requires shape > 0 and scale > 0");
    EObject d=makeDist(bpmnPkg,distName,"WEIBULL",distUnit);
    addParam(bpmnPkg,d,"shape",shape,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"scale",scale*f,distUnit);
    return d;
   }
   case "LogNormalDistribution": {
    double mean=attrDouble(v,"mean"), std=attrDouble(v,"standardDeviation");
    if(std<=0) throw new IllegalArgumentException("LogNormalDistribution requires standardDeviation > 0");
    EObject d=makeDist(bpmnPkg,distName,"LOGNORMAL",distUnit);
    addParam(bpmnPkg,d,"scale",f,distUnit);
    addParam(bpmnPkg,d,"normalMean",mean,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"normalStandardDeviation",std,"DIMENSIONLESS");
    return d;
   }
   case "PoissonDistribution": {
    double mean=attrDouble(v,"mean");
    if(mean<=0) throw new IllegalArgumentException("PoissonDistribution requires mean > 0");
    EObject d=makeDist(bpmnPkg,distName,"POISSON",distUnit);
    addParam(bpmnPkg,d,"mean",mean,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"scale",f,distUnit);
    return d;
   }
   case "BinomialDistribution": {
    double prob=attrDouble(v,"probability"), trials=attrDouble(v,"trials");
    if(prob<0 || prob>1 || trials<1 || trials>1000 || trials!=Math.rint(trials))
     throw new IllegalArgumentException("BinomialDistribution requires 0 <= probability <= 1 and integer trials in 1..1000");
    EObject d=makeDist(bpmnPkg,distName,"BINOMIAL",distUnit);
    addParam(bpmnPkg,d,"probability",prob,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"trials",trials,"DIMENSIONLESS");
    addParam(bpmnPkg,d,"scale",f,distUnit);
    return d;
   }
   case "UserDistribution": {
    boolean discrete="true".equalsIgnoreCase(v.getAttribute("discrete"));
    List<Element> pts=children(v);
    if(pts.size()<2) throw new IllegalArgumentException("UserDistribution requires at least two data points");
    List<Double> vals=new ArrayList<>(), probs=new ArrayList<>();
    for(Element pt:pts) {
     if(!"UserDistributionDataPoint".equals(pt.getLocalName()))
      throw new IllegalArgumentException("Expected UserDistributionDataPoint in UserDistribution");
     double p=attrDouble(pt,"probability");
     if(p<0 || p>1) throw new IllegalArgumentException("UserDistributionDataPoint probability must be in [0, 1]");
     var ptVals=children(pt);
     if(ptVals.size()!=1) throw new IllegalArgumentException("UserDistributionDataPoint requires one parameter value");
     Element pv=ptVals.get(0);
     rejectDynamicAttributes(pv);
     String ptType=pv.getLocalName();
     double x;
     if(ptType.equals("DurationParameter")) {
      if(dimensionless) throw new IllegalArgumentException("Dimensionless distribution cannot use DurationParameter");
      x=java.time.Duration.parse(pv.getAttribute("value")).toNanos()/1e9;
     } else {
      if(!Set.of("NumericParameter","FloatingParameter").contains(ptType))
       throw new IllegalArgumentException("UserDistributionDataPoint requires a constant numeric/floating/duration value");
      if(dimensionless && pv.hasAttribute("timeUnit"))
       throw new IllegalArgumentException("Dimensionless distribution cannot use timeUnit");
      x=Double.parseDouble(pv.getAttribute("value"));
      if(!dimensionless) x*=pv.hasAttribute("timeUnit")?factor(pv.getAttribute("timeUnit")):f;
     }
     if(!Double.isFinite(x) || x<0) throw new IllegalArgumentException("UserDistribution value must be finite and nonnegative");
     vals.add(x); probs.add(p);
    }
    if(discrete) {
     double sum=probs.stream().mapToDouble(Double::doubleValue).sum();
     if(Math.abs(sum-1.0)>1e-9) throw new IllegalArgumentException("Discrete UserDistribution probabilities must sum to 1");
     if(requirePositive && vals.stream().allMatch(x->x==0.0))
      throw new IllegalArgumentException("Arrival UserDistribution cannot be identically zero");
     EObject d=makeDist(bpmnPkg,distName,"DISCRETE",distUnit);
     for(int i=0;i<vals.size();i++) {
      addParam(bpmnPkg,d,"value_"+i,vals.get(i),distUnit);
      addParam(bpmnPkg,d,"prob_"+i,probs.get(i),"DIMENSIONLESS");
     }
     return d;
    } else {
     if(Math.abs(probs.get(0))>1e-9 || Math.abs(probs.get(probs.size()-1)-1.0)>1e-9)
      throw new IllegalArgumentException("Continuous UserDistribution cumulative probabilities must start at 0.0 and end at 1.0");
     for(int i=1;i<vals.size();i++) {
      if(probs.get(i)<=probs.get(i-1))
       throw new IllegalArgumentException("Continuous UserDistribution cumulative probabilities must be strictly increasing");
      if(vals.get(i)<=vals.get(i-1))
       throw new IllegalArgumentException("Continuous UserDistribution values must be strictly increasing");
     }
     EObject d=makeDist(bpmnPkg,distName,"CONTINUOUS",distUnit);
     for(int i=0;i<vals.size();i++) {
      addParam(bpmnPkg,d,"value_"+i,vals.get(i),distUnit);
      addParam(bpmnPkg,d,"cumprob_"+i,probs.get(i),"DIMENSIONLESS");
     }
     return d;
    }
   }
   default:
    throw new IllegalArgumentException("Unsupported BPSim parameter value type: "+type);
  }
 }
 private static String priorityValue(Element parameter) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException("Priority requires exactly one value");
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  String s;
  if(type.equals("NumericParameter")||type.equals("FloatingParameter")) {
   double x=Double.parseDouble(v.getAttribute("value"));
   if(!Double.isFinite(x)) throw new IllegalArgumentException("Priority must be finite");
   s=v.getAttribute("value").trim();
  } else if(type.equals("ExpressionParameter")) {
   s=v.getAttribute("value").trim();
  } else {
   throw new IllegalArgumentException("Unsupported Priority parameter type: "+type);
  }
  if(s.isBlank()||s.matches("(?s).*[\\r\\n'{}].*"))
   throw new IllegalArgumentException("Priority contains unsupported or blank expression: "+s);
  return s;
 }
 private static int positiveInt(Element parameter, String label, int max) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException(label+" requires exactly one constant");
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  if(v.hasAttribute("timeUnit") || !Set.of("NumericParameter","FloatingParameter").contains(v.getLocalName()))
   throw new IllegalArgumentException(label+" requires a dimensionless numeric constant");
  double x=Double.parseDouble(v.getAttribute("value"));
  if(!Double.isFinite(x) || x<1 || x>max || x!=Math.rint(x))
   throw new IllegalArgumentException(label+" must be an integer in 1.."+max);
  return (int)x;
 }
 private static double availabilityValue(Element parameter) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException("Availability requires exactly one constant");
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  if(type.equals("BooleanParameter")) {
   if(Boolean.parseBoolean(v.getAttribute("value"))) return 1.0;
   throw new IllegalArgumentException("Zero availability is not executable");
  }
  if(v.hasAttribute("timeUnit") || !Set.of("NumericParameter","FloatingParameter").contains(type))
   throw new IllegalArgumentException("Availability requires BooleanParameter, NumericParameter, or FloatingParameter");
  double x=Double.parseDouble(v.getAttribute("value"));
  if(!Double.isFinite(x) || x<=0 || x>1.0)
   throw new IllegalArgumentException("Availability must be in (0, 1]");
  return x;
 }
 private static EObject makeAvailabilityDowntime(EPackage pkg, String name, double availability) {
  if(availability>=1.0) return null;
  EObject dt=create(pkg,"BpsimDowntime");
  dt.eSet(dt.eClass().getEStructuralFeature("name"),"Downtime_"+name);
  dt.eSet(dt.eClass().getEStructuralFeature("interval"),3600.0);
  dt.eSet(dt.eClass().getEStructuralFeature("duration"),(1.0-availability)*3600.0);
  dt.eSet(dt.eClass().getEStructuralFeature("firstDowntime"),availability*3600.0);
  dt.eSet(dt.eClass().getEStructuralFeature("immediate"),false);
  return dt;
 }
 private static final java.util.regex.Pattern GET_RESOURCE=java.util.regex.Pattern.compile("^(?:bpsim:)?getResource\\(\\s*['\"]([A-Za-z_][A-Za-z0-9_]*)['\"](?:\\s*,\\s*([0-9]+))?\\s*\\)$");
 private record RoleSelection(EObject resource, int count, boolean explicitCount) {}
 private static RoleSelection selectionValue(Element parameter, Map<String,EObject> ids, boolean allowGetResource) {
  var values=valueChildren(parameter);
  if(values.size()!=1) throw new IllegalArgumentException(parameter.getLocalName()+" requires exactly one value");
  Element v=values.get(0);
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  if(!Set.of("StringParameter","ExpressionParameter").contains(type))
   throw new IllegalArgumentException(parameter.getLocalName()+" requires StringParameter or ExpressionParameter");
  String raw=v.getAttribute("value").trim();
  String resId=raw;
  int count=1;
  boolean explicitCount=false;
  if(allowGetResource) {
   var m=GET_RESOURCE.matcher(raw);
   if(m.matches()) {
    resId=m.group(1);
    if(m.group(2)!=null) {
     count=Integer.parseInt(m.group(2));
     if(count<1 || count>10000) throw new IllegalArgumentException("Resource count in Selection must be in 1..10000");
     explicitCount=true;
    }
   }
  }
  EObject res=ids.get(resId);
  if(res==null || !BpmnPreflight.kind(res,"Resource"))
   throw new IllegalArgumentException("Unknown BPMN Resource in "+parameter.getLocalName()+": "+raw);
  return new RoleSelection(res,count,explicitCount);
 }
 private static boolean isMessageEvent(EObject e) {
  return BpmnPreflight.list(e,"eventDefinitions").stream().anyMatch(d->BpmnPreflight.kind(d,"MessageEventDefinition"));
 }
 private static String sanitizeId(String raw) {
  String s=raw==null?"":raw.trim().replaceAll("[^A-Za-z0-9_]","_");
  if(s.isEmpty()) s="Entity";
  if(!s.substring(0,1).matches("[A-Za-z_]")) s="E_"+s;
  return s;
 }
 private static String formatPropertyLiteral(Element v) {
  rejectDynamicAttributes(v);
  String type=v.getLocalName();
  return switch(type) {
   case "NumericParameter" -> {
    long lv=Long.parseLong(v.getAttribute("value").trim());
    if(v.hasAttribute("timeUnit")) yield (lv*factor(v.getAttribute("timeUnit")))+" [s]";
    yield Long.toString(lv);
   }
   case "FloatingParameter" -> {
    double dv=Double.parseDouble(v.getAttribute("value").trim());
    if(!Double.isFinite(dv)) throw new IllegalArgumentException("Property value must be finite");
    if(v.hasAttribute("timeUnit")) yield (dv*factor(v.getAttribute("timeUnit")))+" [s]";
    yield Double.toString(dv);
   }
   case "BooleanParameter" -> Boolean.parseBoolean(v.getAttribute("value").trim())?"TRUE":"FALSE";
   case "StringParameter" -> {
    String raw=v.getAttribute("value");
    if(raw.matches("(?s).*[\\r\\n'{}].*")) throw new IllegalArgumentException("StringParameter contains unsupported CFG delimiters");
    yield "'"+raw+"'";
   }
   case "ExpressionParameter" -> {
    String raw=v.getAttribute("value").trim();
    if(raw.isBlank()||raw.matches("(?s).*[\\r\\n'{}].*")) throw new IllegalArgumentException("ExpressionParameter contains unsupported or blank expression");
    yield raw;
   }
   default -> throw new IllegalArgumentException("Unsupported Property value type: "+type);
  };
 }
 private static EObject makeExpr(EPackage pkg, String body) {
  EObject e=create(pkg,"BpsimExpression");
  e.eSet(e.eClass().getEStructuralFeature("body"),body);
  return e;
 }
 private static EObject makeMetric(EPackage pkg, String name, String kind, String expression, String unit, List<String> expressions) {
  EObject m=create(pkg,"BpsimMetric");
  m.eSet(m.eClass().getEStructuralFeature("name"),name);
  m.eSet(m.eClass().getEStructuralFeature("kind"),kind);
  if(expression!=null) m.eSet(m.eClass().getEStructuralFeature("expression"),expression);
  if(unit!=null) m.eSet(m.eClass().getEStructuralFeature("unit"),unit);
  if(expressions!=null&&!expressions.isEmpty()) {
   @SuppressWarnings("unchecked")
   var list=(List<EObject>)m.eGet(m.eClass().getEStructuralFeature("expressions"));
   for(String ex:expressions) list.add(makeExpr(pkg,ex));
  }
  return m;
 }

 public static ScenarioSettings apply(Resource bpmn,Path xml,Path schema,String scenarioId) throws Exception {
  var sf=SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
  sf.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,""); sf.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
  var factory=DocumentBuilderFactory.newInstance(); factory.setNamespaceAware(true);
  factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
  factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,""); factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
  var schemaModel=sf.newSchema(schema.toFile());
  var builder=factory.newDocumentBuilder();
  builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler(){public void error(org.xml.sax.SAXParseException e)throws org.xml.sax.SAXException{throw e;} public void fatalError(org.xml.sax.SAXParseException e)throws org.xml.sax.SAXException{throw e;}});
  Element document=builder.parse(xml.toFile()).getDocumentElement();
  schemaModel.newValidator().validate(new javax.xml.transform.dom.DOMSource(document));
  if(!NS.equals(document.getNamespaceURI())||!"BPSimData".equals(document.getLocalName())) throw new IllegalArgumentException("Expected BPSim 2.0 BPSimData");
  Element selected=null;
  for(Element s:children(document)) if(s.getAttribute("id").equals(scenarioId)) selected=s;
  if(selected==null) throw new IllegalArgumentException("Unknown scenario: "+scenarioId);
  if(selected.hasAttribute("inherits")||selected.hasAttribute("result")) throw new IllegalArgumentException("Inherited/result scenarios are not executable yet");
  allowed(selected,"ScenarioParameters","ElementParameters");
  String base="min";
  Double duration=null;
  double warmup=0;
  long seed=1;
  int replications=1;
  boolean traceOutput=false;
  Map<String,String> scenarioProps=new LinkedHashMap<>();
  for(Element s:children(selected)) if(s.getLocalName().equals("ScenarioParameters")) {
   allowed(s,"Duration","Warmup","PropertyParameters");
   for(int i=0;i<s.getAttributes().getLength();i++) {
    String a=s.getAttributes().item(i).getNodeName();
    if(!Set.of("baseTimeUnit","seed","replication","traceOutput").contains(a)&&!a.startsWith("xmlns")) throw new IllegalArgumentException("Scenario setting not executable yet: "+a);
   }
   if(s.hasAttribute("baseTimeUnit")) base=s.getAttribute("baseTimeUnit");
   if(s.hasAttribute("seed")) seed=Long.parseLong(s.getAttribute("seed").trim());
   if(s.hasAttribute("replication")) replications=Integer.parseInt(s.getAttribute("replication").trim());
   if(s.hasAttribute("traceOutput")) traceOutput=Boolean.parseBoolean(s.getAttribute("traceOutput").trim());
   for(Element p:children(s)) {
    if(p.getLocalName().equals("PropertyParameters")) {
     allowed(p,"Property");
     for(Element prop:children(p)) {
      String pName=prop.getAttribute("name").trim();
      if(!pName.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Invalid scenario Property name: "+pName);
      var vals=valueChildren(prop);
      if(vals.size()!=1) throw new IllegalArgumentException("Scenario Property requires exactly one value: "+pName);
      if(scenarioProps.put(pName,formatPropertyLiteral(vals.get(0)))!=null)
       throw new IllegalArgumentException("Duplicate scenario Property: "+pName);
     }
    } else {
     double seconds=value(p,base,false);
     if(p.getLocalName().equals("Duration")) duration=seconds; else warmup=seconds;
    }
   }
  }
  // Bound export fan-out and reject lossy long-to-int conversion for the target.
  if(replications<1||replications>1000) throw new IllegalArgumentException("Supported replication count is 1..1000");
  if(seed<0||seed>Integer.MAX_VALUE-(long)replications+1)
   throw new IllegalArgumentException("Seed and replication range must fit JaamSim substreams 0..2147483647");
  ScenarioSettings settings=new ScenarioSettings(duration,warmup,(int)seed,replications);
  if(duration!=null) settings.runSeconds(duration);
  Map<String,EObject> ids=new HashMap<>();
  bpmn.getAllContents().forEachRemaining(e->{Object id=BpmnPreflight.get(e,"id");if(id instanceof String&&!((String)id).isBlank()){if(ids.put((String)id,e)!=null)throw new IllegalArgumentException("Duplicate BPMN id: "+id);}});
  EPackage bpmnPkg=bpmn.getContents().isEmpty()?null:bpmn.getContents().get(0).eClass().getEPackage();
  Map<EObject,Map<String,Object>> updates=new LinkedHashMap<>();
  Set<EObject> arrivals=new HashSet<>();
  Set<EObject> iceTimed=new HashSet<>();
  Set<EObject> boundaryTimed=new HashSet<>();
  Map<EObject,Map<EObject,RoleSelection>> taskRoles=new LinkedHashMap<>();
  Map<EObject,Integer> taskQty=new LinkedHashMap<>();
  Map<EObject,List<String>> stagedTaskAssignments=new LinkedHashMap<>();
  Map<EObject,List<String>> stagedStartAssignments=new LinkedHashMap<>();
  Map<EObject,List<EObject>> stagedTaskMetrics=new LinkedHashMap<>();
  List<EObject> stagedProcessMetrics=new ArrayList<>();
  for(Element ep:children(selected)) if(ep.getLocalName().equals("ElementParameters")) {
   String ref=ep.getAttribute("elementRef");
   // Resolve QName local part against the separately supplied BPMN model.
   if(ref.contains(":")) {String prefix=ref.substring(0,ref.indexOf(':')); String ns=ep.lookupNamespaceURI(prefix); Object target=BpmnPreflight.get(bpmn.getContents().get(0),"targetNamespace"); if(ns==null||!ns.equals(target))throw new IllegalArgumentException("elementRef namespace does not match BPMN targetNamespace");ref=ref.substring(ref.indexOf(':')+1);}
   EObject target=ids.get(ref);
   if(target==null) throw new IllegalArgumentException("Unresolved elementRef: "+ref);
   allowed(ep,"TimeParameters","ControlParameters","PriorityParameters","ResourceParameters","PropertyParameters");
   var fields=updates.computeIfAbsent(target,k->new LinkedHashMap<>());
   for(Element group:children(ep)) {
    String gName=group.getLocalName();
    if(BpmnPreflight.kind(target,"Task")) {
     if(gName.equals("TimeParameters")) {
      allowed(group,"ProcessingTime");
      for(Element p:children(group)) {
       if(!valueChildren(p).isEmpty()) {
        Object parsed=parseTimeOrDist(bpmnPkg,p,base,"ServiceDist_"+ref,false,false);
        if(parsed instanceof Double) fields.put("Time",parsed);
        else { fields.put("serviceTimeDistribution",parsed); fields.put("Time",0.0); }
       }
       if(!resultRequests(p).isEmpty()) {
        var list=stagedTaskMetrics.computeIfAbsent(target,k->new ArrayList<>());
        if(list.stream().anyMatch(m->"STATISTICS".equals(BpmnPreflight.get(m,"kind"))))
         throw new IllegalArgumentException("At most one Statistics metric is supported per Task: "+ref);
        list.add(makeMetric(bpmnPkg,"Stats_"+sanitizeId(ref),"STATISTICS","this.obj.TotalTime","TIME",null));
       }
      }
     } else if(gName.equals("PriorityParameters")) {
      allowed(group,"Priority");
      for(Element p:children(group)) fields.put("QueuePriority",priorityValue(p));
     } else if(gName.equals("PropertyParameters")) {
      allowed(group,"Property","QueueLength");
      for(Element p:children(group)) {
       if("Property".equals(p.getLocalName())) {
        String pName=p.getAttribute("name").trim();
        if(!pName.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Invalid Property name: "+pName);
        var vals=valueChildren(p);
        var reqs=resultRequests(p);
        if(vals.size()>1 || (vals.isEmpty() && reqs.isEmpty()))
         throw new IllegalArgumentException("Task Property requires a value and/or ResultRequest: "+pName);
        if(vals.size()==1) {
         String rhs=formatPropertyLiteral(vals.get(0));
         stagedTaskAssignments.computeIfAbsent(target,k->new ArrayList<>()).add("this.obj."+pName+" = "+rhs);
        }
        if(!reqs.isEmpty()) {
         var list=stagedTaskMetrics.computeIfAbsent(target,k->new ArrayList<>());
         if(list.stream().anyMatch(m->"STATISTICS".equals(BpmnPreflight.get(m,"kind"))))
          throw new IllegalArgumentException("At most one Statistics metric is supported per Task: "+ref);
         list.add(makeMetric(bpmnPkg,"Stats_"+sanitizeId(ref)+"_"+pName,"STATISTICS","this.obj."+pName,"DIMENSIONLESS",null));
        }
       } else {
        if(!valueChildren(p).isEmpty() || resultRequests(p).isEmpty())
         throw new IllegalArgumentException("QueueLength supports ResultRequest only on Task "+ref);
        stagedProcessMetrics.add(makeMetric(bpmnPkg,"QueueStats_"+sanitizeId(ref),"EXPRESSION_STATISTICS","[Queue_"+sanitizeId(ref)+"].QueueLength","DIMENSIONLESS",null));
       }
      }
     } else if(gName.equals("ResourceParameters")) {
      allowed(group,"Quantity","Selection","Availability","Role");
      for(Element p:children(group)) {
       switch(p.getLocalName()) {
        case "Quantity" -> {
         if(taskQty.put(target,positiveInt(p,"Task Quantity",10000))!=null)
          throw new IllegalArgumentException("Duplicate Quantity on Task "+ref);
        }
        case "Selection" -> {
         RoleSelection rs=selectionValue(p,ids,true);
         taskRoles.computeIfAbsent(target,k->new LinkedHashMap<>()).put(rs.resource(),rs);
        }
        case "Role" -> {
         RoleSelection rs=selectionValue(p,ids,false);
         taskRoles.computeIfAbsent(target,k->new LinkedHashMap<>()).putIfAbsent(rs.resource(),rs);
        }
        case "Availability" -> {
         EObject dt=makeAvailabilityDowntime(bpmnPkg,ref,availabilityValue(p));
         if(dt!=null) fields.put("downtime",dt);
        }
       }
      }
     } else {
      throw new IllegalArgumentException("Unsupported BPSim parameter group "+gName+" on Task "+ref);
     }
    } else if(BpmnPreflight.kind(target,"Resource")) {
     if(!gName.equals("ResourceParameters"))
      throw new IllegalArgumentException("Resource "+ref+" supports ResourceParameters only");
     allowed(group,"Quantity","Availability");
     for(Element p:children(group)) {
      if(p.getLocalName().equals("Quantity")) {
       fields.put("Capacity",positiveInt(p,"Resource Quantity",10000));
      } else {
       EObject dt=makeAvailabilityDowntime(bpmnPkg,ref,availabilityValue(p));
       if(dt!=null) fields.put("downtime",dt);
      }
     }
    } else if(BpmnPreflight.kind(target,"SequenceFlow")) {
     if(gName.equals("ControlParameters")) {
      allowed(group,"Probability");
      for(Element p:children(group)) {
       EObject source=(EObject)BpmnPreflight.get(target,"sourceRef");
       if(!BpmnPreflight.kind(source,"ExclusiveGateway") || BpmnPreflight.list(source,"outgoing").size()<2)
        throw new IllegalArgumentException("Probability requires an outgoing SequenceFlow of an exclusive split: "+ref);
       if(fields.putIfAbsent("BpsimProbability",probability(p))!=null)
        throw new IllegalArgumentException("Duplicate BPSim Probability for "+ref);
      }
     } else if(gName.equals("TimeParameters")) {
      allowed(group,"TransferTime");
      for(Element p:children(group)) {
       Object parsed=parseTimeOrDist(bpmnPkg,p,base,"TransferDist_"+ref,false,false);
       if(parsed instanceof Double) fields.put("TravelTime",parsed);
       else { fields.put("travelTimeDistribution",parsed); fields.put("TravelTime",0.0); }
      }
     } else {
      throw new IllegalArgumentException("Unsupported BPSim parameter group "+gName+" on SequenceFlow "+ref);
     }
    } else if(BpmnPreflight.kind(target,"StartEvent")) {
     if(!BpmnPreflight.kind(target.eContainer(),"Process"))
      throw new IllegalArgumentException("SubProcess StartEvent cannot have BPSim InterTriggerTimer/TriggerCount: "+ref);
     if(isMessageEvent(target))
      throw new IllegalArgumentException("Message StartEvent cannot have BPSim InterTriggerTimer/TriggerCount: "+ref);
     if(gName.equals("ControlParameters")) {
      allowed(group,"InterTriggerTimer","TriggerCount");
      for(Element p:children(group)) {
       if(p.getLocalName().equals("TriggerCount")) {
        double x=value(p,base,true);
        if(x!=Math.rint(x)||x>Integer.MAX_VALUE||x==0)
         throw new IllegalArgumentException("TriggerCount must be 1..2147483647 for this target; zero is not unlimited");
        fields.put("MaxNumber",(int)x);
       } else {
        Object parsed=parseTimeOrDist(bpmnPkg,p,base,"ArrivalDist_"+ref,true,false);
        if(parsed instanceof Double x) {
         if(x==0) throw new IllegalArgumentException("Instantaneous BPSim arrivals are not supported by this target");
         fields.put("InterArrivalTime",x); fields.put("FirstArrivalTime",x);
        } else {
         fields.put("interArrivalDistribution",parsed);
         fields.put("InterArrivalTime",1.0);
         fields.put("FirstArrivalTime",1.0);
         fields.put("UseInterArrivalDistForFirst",true);
        }
        arrivals.add(target);
       }
      }
     } else if(gName.equals("PropertyParameters")) {
      allowed(group,"Property");
      for(Element p:children(group)) {
       String pName=p.getAttribute("name").trim();
       if(!pName.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Invalid Property name: "+pName);
       var vals=valueChildren(p);
       if(vals.size()!=1) throw new IllegalArgumentException("StartEvent Property requires exactly one value: "+pName);
       String rhs=formatPropertyLiteral(vals.get(0));
       stagedStartAssignments.computeIfAbsent(target,k->new ArrayList<>()).add("this.obj."+pName+" = "+rhs);
      }
     } else {
      throw new IllegalArgumentException("Trigger inputs currently require ControlParameters or PropertyParameters on StartEvent "+ref);
     }
    } else if(BpmnPreflight.kind(target,"IntermediateCatchEvent")) {
     if(!gName.equals("TimeParameters"))
      throw new IllegalArgumentException("IntermediateCatchEvent requires TimeParameters: "+ref);
     allowed(group,"Duration","WaitTime","LagTime");
     for(Element p:children(group)) {
      if(fields.containsKey("DelayDuration") || fields.containsKey("delayDistribution"))
       throw new IllegalArgumentException("Specify at most one timing parameter on IntermediateCatchEvent "+ref);
      Object parsed=parseTimeOrDist(bpmnPkg,p,base,"DelayDist_"+ref,false,false);
      if(parsed instanceof Double) fields.put("DelayDuration",parsed);
      else { fields.put("delayDistribution",parsed); fields.put("DelayDuration",0.0); }
      iceTimed.add(target);
     }
    } else if(BpmnPreflight.kind(target,"BoundaryEvent")) {
     if(!gName.equals("TimeParameters"))
      throw new IllegalArgumentException("BoundaryEvent requires TimeParameters: "+ref);
     allowed(group,"Duration","WaitTime","QueueTime");
     for(Element p:children(group)) {
      if(fields.containsKey("RenegeTime") || fields.containsKey("renegeDistribution"))
       throw new IllegalArgumentException("Specify at most one timing parameter on BoundaryEvent "+ref);
      Object parsed=parseTimeOrDist(bpmnPkg,p,base,"RenegeDist_"+ref,false,false);
      if(parsed instanceof Double) fields.put("RenegeTime",parsed);
      else { fields.put("renegeDistribution",parsed); fields.put("RenegeTime",0.0); }
      boundaryTimed.add(target);
     }
    } else if(BpmnPreflight.kind(target,"MessageFlow")) {
     if(!gName.equals("TimeParameters"))
      throw new IllegalArgumentException("Unsupported BPSim parameter group "+gName+" on MessageFlow "+ref);
     allowed(group,"TransferTime");
     for(Element p:children(group)) {
      Object parsed=parseTimeOrDist(bpmnPkg,p,base,"MsgTransferDist_"+ref,false,false);
      if(parsed instanceof Double) fields.put("TravelTime",parsed);
      else { fields.put("travelTimeDistribution",parsed); fields.put("TravelTime",0.0); }
     }
    } else {
     throw new IllegalArgumentException("Unsupported BPSim elementRef target: "+target.eClass().getName()+" "+ref);
    }
   }
  }
  var nodes=new ArrayList<EObject>();bpmn.getAllContents().forEachRemaining(nodes::add);
  Map<EObject,Map<EObject,Integer>> stagedRoleUpdates=new LinkedHashMap<>();
  for(EObject e:nodes) {
   if(BpmnPreflight.kind(e,"Resource")) {
    var rFields=updates.getOrDefault(e,Map.of());
    int cap=rFields.containsKey("Capacity")?(int)rFields.get("Capacity"):((Number)BpmnPreflight.get(e,"Capacity")).intValue();
    boolean hasDt=rFields.containsKey("downtime") || BpmnPreflight.get(e,"downtime")!=null || !BpmnPreflight.list(e,"downtimes").isEmpty();
    if(hasDt && cap>100) throw new IllegalArgumentException("Resource with downtime supports Capacity <= 100");
   }
   if(BpmnPreflight.kind(e,"Task")) {
    updates.computeIfAbsent(e,k->new LinkedHashMap<>()).putIfAbsent("Time",0.0);
    var roles=taskRoles.get(e);
    var existingRoles=BpmnPreflight.list(e,"resources");
    if(roles!=null && !roles.isEmpty()) {
     var qtyMap=stagedRoleUpdates.computeIfAbsent(e,k->new LinkedHashMap<>());
     for(var entry:roles.entrySet()) qtyMap.put(entry.getKey(),entry.getValue().count());
    }
    if(taskQty.containsKey(e)) {
     int q=taskQty.get(e);
     if(roles!=null && !roles.isEmpty()) {
      if(roles.size()>1) throw new IllegalArgumentException("Ambiguous Quantity for Task with multiple roles; specify count in Selection");
      var only=roles.values().iterator().next();
      if(only.explicitCount() && only.count()!=q)
       throw new IllegalArgumentException("Conflicting Selection count and Quantity on Task "+BpmnPreflight.get(e,"id"));
      stagedRoleUpdates.get(e).put(only.resource(),q);
     } else if(!existingRoles.isEmpty()) {
      if(existingRoles.size()>1) throw new IllegalArgumentException("Ambiguous Quantity for Task with multiple existing ResourceRoles");
      EObject res=(EObject)BpmnPreflight.get(existingRoles.get(0),"resourceRef");
      stagedRoleUpdates.computeIfAbsent(e,k->new LinkedHashMap<>()).put(res,q);
     } else {
      updates.get(e).put("Capacity",q);
     }
    }
   }
   if(BpmnPreflight.kind(e,"StartEvent") && BpmnPreflight.kind(e.eContainer(),"Process") && !isMessageEvent(e)) {
    boolean hasPrepopulatedArrival = BpmnPreflight.get(e,"interArrivalDistribution")!=null;
    if(!arrivals.contains(e) && !hasPrepopulatedArrival)
     throw new IllegalArgumentException("Start has no BPSim InterTriggerTimer; it must not inherit the legacy one-second default");
    if(!((List<?>)BpmnPreflight.get(e,"eventDefinitions")).isEmpty())
     throw new IllegalArgumentException("BPSim and BPMN timer definitions require an explicit precedence policy");
    var f=updates.computeIfAbsent(e,k->new LinkedHashMap<>());
    f.putIfAbsent("MaxNumber",0);
    f.put("EntitiesPerArrival",1);
    if(hasPrepopulatedArrival && !arrivals.contains(e)) {
     f.putIfAbsent("InterArrivalTime",1.0);
     f.putIfAbsent("FirstArrivalTime",1.0);
    }
   }
   if(BpmnPreflight.kind(e,"IntermediateCatchEvent") && iceTimed.contains(e) && !BpmnPreflight.list(e,"eventDefinitions").isEmpty())
    throw new IllegalArgumentException("BPSim and BPMN timer definitions require an explicit precedence policy");
   if(BpmnPreflight.kind(e,"BoundaryEvent") && boundaryTimed.contains(e) && !BpmnPreflight.list(e,"eventDefinitions").isEmpty())
    throw new IllegalArgumentException("BPSim and BPMN timer definitions require an explicit precedence policy");
   if(BpmnPreflight.kind(e,"ExclusiveGateway")) {
    var outgoing=BpmnPreflight.list(e,"outgoing");
    if(outgoing.size()==1) {
     EObject flow=outgoing.get(0);
     if(BpmnPreflight.get(flow,"conditionExpression")!=null)
      throw new IllegalArgumentException("BPSim single-output XOR must not have a condition that would be ignored");
     updates.computeIfAbsent(e,k->new LinkedHashMap<>()).put("Choice","1");
    } else if(outgoing.size()>1) {
     boolean hasAnyProb = outgoing.stream().anyMatch(flow -> updates.getOrDefault(flow,Map.of()).containsKey("BpsimProbability"));
     Object chObj = BpmnPreflight.get(e,"Choice");
     boolean hasCondOrChoice = Boolean.TRUE.equals(BpmnPreflight.get(e,"UseConditionalRouting"))
         || (chObj instanceof String s && !s.isBlank());
     if(hasAnyProb && hasCondOrChoice)
      throw new IllegalArgumentException("Probability routing cannot be combined with Choice or condition expressions on "+BpmnPreflight.get(e,"id"));
     if(!hasAnyProb && hasCondOrChoice) {
      // Conditional / Choice-based XOR is validated by BpmnPreflight.
     } else {
      for(EObject flow:outgoing) if(!updates.getOrDefault(flow,Map.of()).containsKey("BpsimProbability"))
       throw new IllegalArgumentException("BPSim Probability is required on every outgoing flow of exclusive split "
           +BpmnPreflight.get(e,"id")+"; missing "+BpmnPreflight.get(flow,"id"));
     }
    } else {
     throw new IllegalArgumentException("ExclusiveGateway must have at least one outgoing flow");
    }
   }
   if(BpmnPreflight.kind(e,"SequenceFlow") && BpmnPreflight.get(e,"BpsimProbability")!=null)
    throw new IllegalArgumentException("BPSim routing probabilities must come from the selected scenario");
   if(BpmnPreflight.kind(e,"SequenceFlow") || BpmnPreflight.kind(e,"MessageFlow")) {
    var sfFields=updates.computeIfAbsent(e,k->new LinkedHashMap<>());
    if(!sfFields.containsKey("TravelTime") && !sfFields.containsKey("travelTimeDistribution"))
     sfFields.put("TravelTime",0.0);
   }
  }
  updates.forEach((e,fields)->fields.forEach((f,v)->e.eSet(e.eClass().getEStructuralFeature(f),v)));
  stagedRoleUpdates.forEach((task,roleCounts)->{
   @SuppressWarnings("unchecked")
   var list=(List<EObject>)task.eGet(task.eClass().getEStructuralFeature("resources"));
   roleCounts.forEach((res,qty)->{
    EObject existing=list.stream().filter(rr->BpmnPreflight.get(rr,"resourceRef")==res).findFirst().orElse(null);
    if(existing==null) {
     existing=create(bpmnPkg,"ResourceRole");
     existing.eSet(existing.eClass().getEStructuralFeature("name"),String.valueOf(BpmnPreflight.get(res,"name")));
     existing.eSet(existing.eClass().getEStructuralFeature("resourceRef"),res);
     list.add(existing);
    }
    existing.eSet(existing.eClass().getEStructuralFeature("Quantity"),qty);
   });
  });
  EObject firstProcess=nodes.stream().filter(e->BpmnPreflight.kind(e,"Process")).findFirst().orElse(null);
  if(firstProcess!=null) {
   if(!scenarioProps.isEmpty()) {
    @SuppressWarnings("unchecked")
    var props=(List<EObject>)firstProcess.eGet(firstProcess.eClass().getEStructuralFeature("properties"));
    scenarioProps.forEach((pName,initVal)->{
     EObject existing=props.stream().filter(pr->pName.equals(BpmnPreflight.get(pr,"name"))).findFirst().orElse(null);
     if(existing==null) {
      existing=create(bpmnPkg,"Property");
      existing.eSet(existing.eClass().getEStructuralFeature("id"),"Prop_"+pName);
      existing.eSet(existing.eClass().getEStructuralFeature("name"),pName);
      props.add(existing);
     }
     existing.eSet(existing.eClass().getEStructuralFeature("InitialValue"),initVal);
    });
   }
   @SuppressWarnings("unchecked")
   var pMetrics=(List<EObject>)firstProcess.eGet(firstProcess.eClass().getEStructuralFeature("metrics"));
   pMetrics.addAll(stagedProcessMetrics);
   if(traceOutput) {
    List<String> traces=new ArrayList<>();
    for(EObject t:nodes) {
     if(BpmnPreflight.kind(t,"Task") && BpmnPreflight.kind(t.eContainer(),"Process")) {
      String tid=String.valueOf(BpmnPreflight.get(t,"id"));
      traces.add("[Queue_"+sanitizeId(tid)+"].QueueLength");
     }
    }
    if(traces.isEmpty()) traces.add("this.SimTime/1[s]");
    pMetrics.add(makeMetric(bpmnPkg,"ScenarioTrace","EXPRESSION_LOGGER",null,null,traces));
   }
  }
  stagedTaskAssignments.forEach((task,exprs)->{
   @SuppressWarnings("unchecked")
   var list=(List<EObject>)task.eGet(task.eClass().getEStructuralFeature("assignments"));
   for(String ex:exprs) list.add(makeExpr(bpmnPkg,ex));
  });
  stagedStartAssignments.forEach((start,exprs)->{
   @SuppressWarnings("unchecked")
   var list=(List<EObject>)start.eGet(start.eClass().getEStructuralFeature("assignments"));
   for(String ex:exprs) list.add(makeExpr(bpmnPkg,ex));
  });
  stagedTaskMetrics.forEach((task,ms)->{
   @SuppressWarnings("unchecked")
   var list=(List<EObject>)task.eGet(task.eClass().getEStructuralFeature("metrics"));
   list.addAll(ms);
  });
  return settings;
 }
}
