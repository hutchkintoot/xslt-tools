<?xml version="1.0" encoding="UTF-8"?>
<!-- XSLT 3.0: initial template (no source needed), maps, text value templates, xsl:iterate -->
<xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:xs="http://www.w3.org/2001/XMLSchema"
                xmlns:map="http://www.w3.org/2005/xpath-functions/map"
                exclude-result-prefixes="#all"
                expand-text="yes">
  <xsl:output method="text"/>
  <xsl:mode on-no-match="shallow-skip"/>

  <xsl:param name="books" select="doc('../data/books.xml')"/>

  <xsl:template name="xsl:initial-template">
    <xsl:variable name="by-decade" as="map(xs:integer, xs:string*)"
                  select="map:merge(for $b in $books//book
                                    return map{ xs:integer(floor($b/@year div 10) * 10) : string($b/title) },
                                    map{ 'duplicates': 'combine' })"/>
    <xsl:for-each select="sort(map:keys($by-decade))">
      <xsl:text>{.}s: {string-join($by-decade(.), '; ')}&#10;</xsl:text>
    </xsl:for-each>
    <xsl:iterate select="$books//book">
      <xsl:param name="running" as="xs:decimal" select="0"/>
      <xsl:on-completion>Total: {format-number($running, '0.00')}&#10;</xsl:on-completion>
      <xsl:next-iteration>
        <xsl:with-param name="running" select="$running + xs:decimal(price)"/>
      </xsl:next-iteration>
    </xsl:iterate>
  </xsl:template>
</xsl:stylesheet>
