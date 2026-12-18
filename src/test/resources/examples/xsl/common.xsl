<?xml version="1.0" encoding="UTF-8"?>
<!-- A module included by v2-group.xsl: it uses $currency, which is declared there. -->
<xsl:stylesheet version="2.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:xs="http://www.w3.org/2001/XMLSchema"
                xmlns:f="urn:example:functions"
                xmlns:xd="http://www.oxygenxml.com/ns/doc/xsl"
                exclude-result-prefixes="xs f xd">

  <xd:doc>
    <xd:short>Formats an amount as money, in the currency given by $currency.</xd:short>
  </xd:doc>
  <xsl:function name="f:money" as="xs:string">
    <xsl:param name="amount" as="xs:decimal"/>
    <xsl:sequence select="concat($currency, format-number($amount, '#,##0.00'))"/>
  </xsl:function>

  <!-- A label with a count, such as "books (3)". -->
  <xsl:function name="f:label" as="xs:string">
    <xsl:param name="name" as="xs:string"/>
    <xsl:param name="n" as="xs:integer"/>
    <xsl:sequence select="concat($name, ' (', $n, ')')"/>
  </xsl:function>

  <xsl:template name="footer">
    <xsl:param name="count" as="xs:integer"/>
    <p class="footer"><xsl:value-of select="$count"/> books</p>
  </xsl:template>
</xsl:stylesheet>
