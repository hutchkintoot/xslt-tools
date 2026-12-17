<?xml version="1.0" encoding="UTF-8"?>
<!-- XSLT 2.0: for-each-group, stylesheet functions, include -->
<xsl:stylesheet version="2.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:xs="http://www.w3.org/2001/XMLSchema"
                xmlns:f="urn:example:functions"
                exclude-result-prefixes="xs f">
  <xsl:include href="common.xsl"/>
  <xsl:output method="xml" indent="yes"/>

  <xsl:param name="currency" select="'$'"/>

  <xsl:template match="/library">
    <authors>
      <xsl:for-each-group select="book" group-by="author">
        <xsl:sort select="current-grouping-key()"/>
        <xsl:variable name="total" select="sum(current-group()/xs:decimal(price))" as="xs:decimal"/>
        <author name="{current-grouping-key()}" books="{count(current-group())}" total="{f:money($total)}">
          <xsl:apply-templates select="current-group()"/>
        </author>
      </xsl:for-each-group>
      <xsl:call-template name="footer">
        <xsl:with-param name="count" select="count(book)"/>
      </xsl:call-template>
    </authors>
  </xsl:template>

  <xsl:template match="book">
    <title year="{@year}"><xsl:value-of select="upper-case(title)"/></title>
  </xsl:template>
</xsl:stylesheet>
